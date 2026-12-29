package com.flowdictation.android

/** One diarized stretch of speech, in seconds, before transcript text exists. */
data class DiarizedSegment(
    val startSec: Float,
    val endSec: Float,
    val speaker: Int,
)

/** A run of one speaker's segments merged across short pauses. */
data class SpeakerTurn(
    val speaker: Int,
    val startSec: Float,
    val endSec: Float,
)

/**
 * Pure composition of a meeting transcript from diarization output:
 * segment merging into turns, cluster naming from enrolled voice profiles,
 * and the rendered speaker-labelled document. Kept free of sherpa types so
 * every rule is unit-testable; [MeetingDiarizer] produces the segments.
 */
object MeetingTranscript {

    /** Pauses shorter than this inside one speaker stay one turn. */
    const val MAX_GAP_SEC = 1.5f

    /** Turns shorter than this are diarization jitter, not speech turns. */
    const val MIN_TURN_SEC = 0.4f

    /**
     * Merges adjacent same-speaker segments separated by at most
     * [MAX_GAP_SEC] into turns and drops turns shorter than [MIN_TURN_SEC].
     * Segments are consumed in time order regardless of input order.
     */
    fun turns(segments: List<DiarizedSegment>): List<SpeakerTurn> {
        val sorted = segments
            .filter { it.endSec > it.startSec }
            .sortedWith(compareBy({ it.startSec }, { it.endSec }))
        val merged = ArrayList<SpeakerTurn>()
        for (segment in sorted) {
            val last = merged.lastOrNull()
            if (last != null && last.speaker == segment.speaker &&
                segment.startSec - last.endSec <= MAX_GAP_SEC
            ) {
                merged[merged.lastIndex] = last.copy(endSec = maxOf(last.endSec, segment.endSec))
            } else {
                merged.add(SpeakerTurn(segment.speaker, segment.startSec, segment.endSec))
            }
        }
        val kept = merged.filter { it.endSec - it.startSec >= MIN_TURN_SEC }
        // R13: dropping a jitter turn can leave the SAME speaker in two
        // adjacent turns (a 0.2 s blip of another cluster sat between
        // two stretches of one voice). The document would print that
        // speaker's label twice back to back for what was one stretch
        // of speech. Re-merge neighbours the drop separated, under the
        // same gap rule as the first pass.
        val result = ArrayList<SpeakerTurn>()
        for (turn in kept) {
            val last = result.lastOrNull()
            if (last != null && last.speaker == turn.speaker &&
                turn.startSec - last.endSec <= MAX_GAP_SEC
            ) {
                result[result.lastIndex] = last.copy(endSec = maxOf(last.endSec, turn.endSec))
            } else {
                result.add(turn)
            }
        }
        return result
    }

    /** Display name for a cluster: an enrolled name, else "Speaker N" (1-based). */
    fun speakerName(speaker: Int, names: Map<Int, String>): String =
        names[speaker] ?: "Speaker ${speaker + 1}"

    /**
     * The turns the document actually contains, each paired with its
     * transcript: those whose transcript is non-blank. Anything that
     * counts turns or speakers in the document (the job's summary)
     * must count this list, so the counts cannot drift from [render].
     */
    fun keptTurns(turns: List<SpeakerTurn>, texts: List<String>): List<Pair<SpeakerTurn, String>> {
        require(turns.size == texts.size) { "Every turn needs exactly one transcript" }
        return turns.zip(texts).filter { (_, text) -> text.isNotBlank() }
    }

    /**
     * Renders the labelled document: one paragraph per turn,
     * "Name: words". Turns whose transcript is blank are omitted — a turn
     * the recognizer heard nothing in should not print an empty label.
     */
    fun render(turns: List<SpeakerTurn>, texts: List<String>, names: Map<Int, String>): String {
        val out = StringBuilder()
        for ((turn, text) in keptTurns(turns, texts)) {
            if (out.isNotEmpty()) out.append("\n\n")
            out.append(speakerName(turn.speaker, names)).append(": ").append(text.trim())
        }
        return out.toString()
    }
}

/**
 * Names diarization clusters from enrolled voice profiles. A cluster's
 * centroid embedding (same model + extractor as the profiles — anything
 * else is not comparable and is skipped) names the cluster when the cosine
 * similarity clears [VoiceGate.MATCH_THRESHOLD], the gate's lenient floor.
 * One profile can name at most one cluster: the strongest match wins, so
 * two similar clusters cannot both claim to be the same person.
 */
object MeetingSpeakerNamer {

    fun nameSpeakers(
        centroids: Map<Int, FloatArray>,
        namedProfiles: List<Pair<String, VoiceProfile>>,
        verifierId: String,
    ): Map<Int, String> {
        val candidates = ArrayList<Triple<Int, String, Float>>()
        for ((speaker, centroid) in centroids) {
            for ((name, profile) in namedProfiles) {
                if (profile.verifierId != verifierId) continue
                if (profile.embedding.size != centroid.size) continue
                val score = VoiceGate.cosineSimilarity(centroid, profile.embedding)
                if (score >= VoiceGate.MATCH_THRESHOLD) {
                    candidates.add(Triple(speaker, name, score))
                }
            }
        }
        // Strongest claims first; each speaker and each name used once.
        val result = LinkedHashMap<Int, String>()
        val usedNames = HashSet<String>()
        for ((speaker, name, _) in candidates.sortedByDescending { it.third }) {
            if (speaker in result || name in usedNames) continue
            result[speaker] = name
            usedNames.add(name)
        }
        return result
    }
}
