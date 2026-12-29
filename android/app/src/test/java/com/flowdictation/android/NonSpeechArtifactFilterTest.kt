package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 15 Stream C — C9 + C10: bracketed non-speech caption artifacts
 * are empty at the formatting layer, and the filter can never eat real
 * words.
 *
 * C9: "[ Silence ]" (the exact F-07 string) and its family are treated
 * as an empty take by BOTH formatting paths (engine and legacy), so an
 * artifact is never delivered, never saved and never word-counted.
 *
 * C10: the filter fires only when the ENTIRE take is an artifact after
 * trim/case normalisation — the adversarial pins below are the point.
 */
class NonSpeechArtifactFilterTest {

    private val on = PipelineSettings(formatting = true, commands = true, cleanup = false)
    private val off = PipelineSettings(formatting = false, commands = true, cleanup = false)
    private val prose = FieldClassification(FieldKind.PROSE, true)

    private fun destination() =
        Destination("com.example.app", prose, WritingStyle.NOTES, "", "")

    // -- C9: the artifact family reads as empty -------------------------------

    @Test fun theExactF07StringIsAnArtifact() {
        assertTrue(NonSpeechArtifacts.isArtifactOnly("[ Silence ]"))
    }

    @Test fun theArtifactFamilyIsRecognised() {
        listOf(
            "[ Silence ]", "[silence]", "(silence)", "( Silence )",
            "[inaudible]", "[ Inaudible ]", "(inaudible)",
            "[BLANK_AUDIO]", "[ blank_audio ]",
            "[Music]", "(applause)", "[background noise]",
            "  [ Silence ]  ", "[SILENCE]", "[ Silence ].",
            "[ Silence ] [ Silence ]", "[inaudible] [BLANK_AUDIO]",
        ).forEach { take ->
            assertTrue("expected artifact: <$take>", NonSpeechArtifacts.isArtifactOnly(take))
            assertEquals("", NonSpeechArtifacts.effectiveText(take))
        }
    }

    @Test fun artifactTakeFormatsToEmptyOnTheEnginePath() {
        val result = FormattingPipeline.run("[ Silence ]", emptyList(), on, destination())
        assertEquals("", result.text)
    }

    @Test fun artifactTakeFormatsToEmptyOnTheLegacyPath() {
        val result = FormattingPipeline.run("[ Silence ]", emptyList(), off, destination())
        assertEquals("", result.text)
        // And at the legacy pipeline's own seam:
        assertEquals("", TranscriptProcessing.process("[ Silence ]", emptyList(), true, false))
        assertEquals("", TranscriptProcessing.process("[BLANK_AUDIO]", emptyList(), true, true))
    }

    @Test fun artifactTakeFormatsToEmptyForTheAppsOwnEditorToo() {
        // Null destination (in-app editor / voice note): same layer, same rule.
        assertEquals("", FormattingPipeline.run("[ Silence ]", emptyList(), on, null).text)
        assertEquals("", FormattingPipeline.run("(silence)", emptyList(), off, null).text)
    }

    @Test fun blankIsEmptyAlreadyNotAnArtifact() {
        assertFalse(NonSpeechArtifacts.isArtifactOnly(""))
        assertFalse(NonSpeechArtifacts.isArtifactOnly("   "))
    }

    // -- C10: adversarial pins — real words are never eaten -------------------

    @Test fun sicInsideASentenceSurvives() {
        val take = "He wrote [sic] in the margin and kept going."
        assertFalse(NonSpeechArtifacts.isArtifactOnly(take))
        assertEquals(take, NonSpeechArtifacts.effectiveText(take))
        assertTrue(
            FormattingPipeline.run(take, emptyList(), on, destination()).text.contains("[sic]"),
        )
    }

    @Test fun spokenWordsBracketSilenceBracketSurvive() {
        // A take literally saying the words "bracket silence bracket"
        // has no brackets at all — nothing may eat it.
        val take = "bracket silence bracket"
        assertFalse(NonSpeechArtifacts.isArtifactOnly(take))
        assertEquals(take, NonSpeechArtifacts.effectiveText(take))
    }

    @Test fun mixedArtifactAndSpeechSurvivesWhole() {
        // The filter never edits: artifact + speech is speech, returned
        // byte-for-byte at the policy seam.
        listOf(
            "[ Silence ] hello there",
            "hello there [ Silence ]",
            "[inaudible] then he said no",
            "[ Silence ] and then [inaudible] words",
        ).forEach { take ->
            assertFalse("must survive: <$take>", NonSpeechArtifacts.isArtifactOnly(take))
            assertEquals(take, NonSpeechArtifacts.effectiveText(take))
        }
    }

    @Test fun aTakeThatIsOnlyANonArtifactBracketSurvives() {
        // A whole take of "[sic]" alone is odd but it is the user's
        // words, not a known non-speech caption.
        assertFalse(NonSpeechArtifacts.isArtifactOnly("[sic]"))
        assertFalse(NonSpeechArtifacts.isArtifactOnly("[laughter is the best medicine]"))
        assertFalse(NonSpeechArtifacts.isArtifactOnly("(see the note)"))
    }

    @Test fun ordinarySpeechContainingArtifactWordsSurvives() {
        assertFalse(NonSpeechArtifacts.isArtifactOnly("Silence is golden."))
        assertFalse(NonSpeechArtifacts.isArtifactOnly("The music was inaudible from here."))
        assertFalse(NonSpeechArtifacts.isArtifactOnly("silence"))
    }
}
