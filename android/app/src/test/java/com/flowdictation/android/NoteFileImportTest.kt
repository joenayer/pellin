package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * SEED-5: the "Transcribe a file" import decision — a picked file becomes
 * a voice note only when it is a WAV the transcription worker can read
 * (PCM16 mono at 16 kHz, the facts [WavPcmReader] requires), with its
 * duration taken from the audio data and its title from the picked file's
 * display name. Everything else is refused before a note exists.
 */
class NoteFileImportTest {

    private fun accept(headerBytes: ByteArray, fileLength: Long, name: String?): NoteFileImport.Decision.Accept {
        val decision = NoteFileImport.decide(headerBytes, fileLength, name)
        assertTrue("expected Accept, was $decision", decision is NoteFileImport.Decision.Accept)
        return decision as NoteFileImport.Decision.Accept
    }

    @Test
    fun validWavHeaderAcceptedWithCorrectDuration() {
        // 4.6 s of PCM16 mono at 16 kHz is 147,200 data bytes (SEED-14 math).
        val header = WavFile.header(dataBytes = 147_200)
        val accepted = accept(header, fileLength = 44L + 147_200, name = "Team call.wav")
        assertEquals(4600L, accepted.durationMs)
        assertEquals("Team call", accepted.title)
    }

    @Test
    fun subSecondWavAcceptedWithItsDuration() {
        val header = WavFile.header(dataBytes = 16_000)
        val accepted = accept(header, fileLength = 44L + 16_000, name = null)
        assertEquals(500L, accepted.durationMs)
        // No display name: empty title, so the library's untitled-note
        // naming (the recording date) applies.
        assertEquals("", accepted.title)
    }

    @Test
    fun nonWavBytesRefused() {
        val decision = NoteFileImport.decide(
            "this is an mp3 or something else entirely".toByteArray(),
            fileLength = 100_000,
            displayName = "song.mp3",
        )
        assertEquals(NoteFileImport.Decision.Refuse, decision)
        assertEquals(NoteFileImport.Decision.Refuse, NoteFileImport.decide(ByteArray(64), 64, "x.wav"))
    }

    @Test
    fun emptyFileRefused() {
        assertEquals(
            NoteFileImport.Decision.Refuse,
            NoteFileImport.decide(ByteArray(0), fileLength = 0, displayName = "empty.wav"),
        )
    }

    @Test
    fun headerOnlyFileRefused() {
        // A complete header claiming audio, but no audio bytes behind it:
        // zero length, the same case the recording path fails rather than
        // transcribes.
        val header = WavFile.header(dataBytes = 3200)
        assertEquals(
            NoteFileImport.Decision.Refuse,
            NoteFileImport.decide(header, fileLength = 44, displayName = "husk.wav"),
        )
    }

    @Test
    fun headerClaimingMoreDataThanTheFileHoldsCountsTheRealBytes() {
        // The header claims 4.6 s; the file holds 2.3 s. WavPcmReader reads
        // to the end of the real bytes, so the duration counts what is
        // actually there, not the claimed count.
        val header = WavFile.header(dataBytes = 147_200)
        val accepted = accept(header, fileLength = 44L + 73_600, name = "cut off.wav")
        assertEquals(2300L, accepted.durationMs)
    }

    @Test
    fun wavTheReaderCannotReadIsRefused() {
        // A readable WAV at the wrong sample rate: WavPcmReader requires
        // 16 kHz mono PCM16, so accepting it would create a note that can
        // only fail in transcription.
        val wrongRate = WavFile.header(dataBytes = 3200, sampleRate = 8000)
        assertEquals(
            NoteFileImport.Decision.Refuse,
            NoteFileImport.decide(wrongRate, fileLength = 44L + 3200, displayName = "old.wav"),
        )
        // Stereo: patch the channel count of a canonical header to 2.
        val stereo = WavFile.header(dataBytes = 3200)
        stereo[22] = 2
        assertEquals(
            NoteFileImport.Decision.Refuse,
            NoteFileImport.decide(stereo, fileLength = 44L + 3200, displayName = "stereo.wav"),
        )
    }

    @Test
    fun titleComesFromTheDisplayNameWithoutItsExtension() {
        assertEquals("Team call", NoteFileImport.titleFor("Team call.wav"))
        assertEquals("Team call", NoteFileImport.titleFor("Team call.WAV"))
        assertEquals("my.note.take", NoteFileImport.titleFor("my.note.take.wav"))
        assertEquals("Recording", NoteFileImport.titleFor("Recording"))
        assertEquals("spaced name", NoteFileImport.titleFor("  spaced name .wav "))
        assertEquals("", NoteFileImport.titleFor(null))
        assertEquals("", NoteFileImport.titleFor("   "))
    }

    @Test
    fun refusalMessageIsThePlainSentence() {
        assertEquals(
            "That file could not be read as a recording. Choose a WAV file.",
            NoteFileImport.REFUSAL_MESSAGE,
        )
    }

    /** Plain-file [VoiceNoteFileIo], as in VoiceNoteStoreCorruptFileR2Test. */
    private class PlainFileIo(private val file: File) : VoiceNoteFileIo {
        override fun readTextOrNull(): String? =
            if (file.exists()) file.readText() else null

        override fun writeText(text: String) {
            file.writeText(text)
        }
    }

    @Test
    fun importedNoteLandsPendingWithDurationAndTitle() {
        val dir = Files.createTempDirectory("voice-note-import-test").toFile()
        val store = VoiceNoteStore(dir, PlainFileIo(File(dir, "index.json")))
        val recording = store.createRecording(nowMs = 1_000)
        val imported = store.createImported(durationMs = 4600, title = "Team call", nowMs = 1_000)

        // Ids never collide, even in the same millisecond as a recording.
        assertEquals(1_000L, recording.id)
        assertEquals(1_001L, imported.id)
        assertEquals(NoteTranscriptionState.PENDING, imported.state)
        assertEquals(4600L, imported.durationMs)
        assertEquals("Team call", imported.title)
        assertEquals("note-1001.wav", imported.audioFileName)
        // Newest first, like every note; the recording is untouched.
        assertEquals(listOf(imported.id, recording.id), store.load().map { it.id })
        assertEquals(NoteTranscriptionState.RECORDING, store.get(recording.id)?.state)
    }
}
