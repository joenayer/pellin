package com.flowdictation.android

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * GAP-1: the on-disk snapshot of the exclusions picker's
 * (package, label) list, as a pure codec (org.json +
 * [MessageDigest] only) so the format, the fingerprint and the
 * invalidation check are unit-testable; [BubbleExclusionsActivity]
 * owns the file itself. This mirrors the [VoiceNoteIndex] seam.
 *
 * The functions below are moved verbatim from the Activity's former
 * private `snapshotFingerprint` / `writeDiskSnapshot` /
 * `readDiskSnapshot`: no string or format change, so a snapshot
 * written by 2.3.14 still loads byte-for-byte identically.
 *
 * The fingerprint covers the sorted package set only — not the
 * labels (see `BubbleExclusionsSnapshotTest.labelOnlyTamper_isAcceptedByDesign`).
 * A stale label is corrected by the picker's same-visit background
 * refresh, not by this check.
 */
object BubbleExclusionsSnapshot {

    /** A hash of the sorted package set, stored beside the snapshot it describes. */
    fun fingerprint(packages: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(packages.sorted().joinToString("\n").toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** The snapshot as JSON text: `{"fingerprint": …, "apps": [[pkg, label], …]}`. */
    fun encode(apps: List<Pair<String, String>>): String {
        val array = JSONArray()
        for ((pkg, label) in apps) array.put(JSONArray().put(pkg).put(label))
        val json = JSONObject()
            .put("fingerprint", fingerprint(apps.map { it.first }))
            .put("apps", array)
        return json.toString()
    }

    /** The persisted snapshot, or null when corrupt or its fingerprint does not check out. */
    fun decode(text: String): List<Pair<String, String>>? = runCatching {
        val json = JSONObject(text)
        val array = json.getJSONArray("apps")
        val apps = ArrayList<Pair<String, String>>(array.length())
        for (i in 0 until array.length()) {
            val pair = array.getJSONArray(i)
            apps += pair.getString(0) to pair.getString(1)
        }
        if (json.getString("fingerprint") != fingerprint(apps.map { it.first })) null
        else apps
    }.getOrNull()
}
