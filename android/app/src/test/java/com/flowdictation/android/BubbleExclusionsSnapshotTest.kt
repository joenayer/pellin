package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GAP-1: the picker's disk snapshot ([BubbleExclusionsSnapshot]) —
 * its format, its package-set fingerprint and the fingerprint
 * invalidation check. The `PACKAGE_*` invalidation receiver stays
 * out of scope here: it is Android-bound and covered as a device
 * check, not faked as a unit test.
 */
class BubbleExclusionsSnapshotTest {

    @Test fun validRoundTrip_preservesPairsAndOrder() {
        // Deliberately unsorted: decode preserves file order; only
        // the fingerprint sorts.
        val apps = listOf(
            "com.zeta" to "Zeta",
            "com.a" to "Alpha",
            "com.m" to "Mango",
        )
        assertEquals(apps, BubbleExclusionsSnapshot.decode(BubbleExclusionsSnapshot.encode(apps)))
    }

    @Test fun fingerprint_isOrderIndependentButPackageSensitive() {
        val ordered = BubbleExclusionsSnapshot.fingerprint(listOf("com.a", "com.b"))
        assertEquals(ordered, BubbleExclusionsSnapshot.fingerprint(listOf("com.b", "com.a")))
        // Golden vector: SHA-256 of "com.a\ncom.b".
        assertEquals(
            "705d4741b372f6ffab1bd64ca15759f2e70daabc30879317560e919be41ad8e0",
            ordered)
        assertTrue(ordered != BubbleExclusionsSnapshot.fingerprint(listOf("com.a", "com.b", "com.c")))
        assertTrue(ordered != BubbleExclusionsSnapshot.fingerprint(listOf("com.a")))
        assertTrue(ordered != BubbleExclusionsSnapshot.fingerprint(listOf("com.a", "com.c")))
    }

    @Test fun corruptJson_isIgnored() {
        assertNull(BubbleExclusionsSnapshot.decode("this is not json {{{"))
        assertNull(BubbleExclusionsSnapshot.decode(""))
        assertNull(BubbleExclusionsSnapshot.decode("[]"))
        assertNull(BubbleExclusionsSnapshot.decode("{}"))
    }

    @Test fun fingerprintMismatch_isIgnored() {
        val apps = listOf("com.a" to "Alpha", "com.b" to "Beta")
        val encoded = BubbleExclusionsSnapshot.encode(apps)
        // (a) One package name changed in the JSON text: the stored
        // fingerprint no longer describes the package set.
        assertNull(BubbleExclusionsSnapshot.decode(encoded.replace("com.b", "com.c")))
        // (b) The fingerprint value itself replaced with zeros.
        val fingerprint = BubbleExclusionsSnapshot.fingerprint(apps.map { it.first })
        assertNull(BubbleExclusionsSnapshot.decode(encoded.replace(fingerprint, "0".repeat(64))))
    }

    @Test fun labelOnlyTamper_isAcceptedByDesign() {
        // Pins a real property of the design, not an oversight: the
        // fingerprint covers the package set only, so a wrong label
        // is not detected here. It is corrected by the picker's
        // same-visit background refresh (GAP-1 in hunt-gaps.md).
        val apps = listOf("com.a" to "Alpha", "com.b" to "Beta")
        val tampered = BubbleExclusionsSnapshot.encode(apps).replace("Alpha", "Altered")
        assertEquals(
            listOf("com.a" to "Altered", "com.b" to "Beta"),
            BubbleExclusionsSnapshot.decode(tampered))
    }

    @Test fun malformedEntries_areIgnored() {
        // An apps entry that is not a 2-element array.
        assertNull(BubbleExclusionsSnapshot.decode(
            """{"fingerprint":"x","apps":[["com.a"]]}"""))
        // A non-string element in an entry.
        assertNull(BubbleExclusionsSnapshot.decode(
            """{"fingerprint":"x","apps":[["com.a",42]]}"""))
        // A missing fingerprint key.
        assertNull(BubbleExclusionsSnapshot.decode(
            """{"apps":[["com.a","Alpha"]]}"""))
    }

    @Test fun emptySet_roundTripsAsEmptyNotNull() {
        // "Phone has no apps" must not read as "snapshot is corrupt".
        val decoded = BubbleExclusionsSnapshot.decode(
            BubbleExclusionsSnapshot.encode(emptyList()))
        assertNotNull(decoded)
        assertEquals(emptyList<Pair<String, String>>(), decoded)
        // SHA-256 of the empty string.
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            BubbleExclusionsSnapshot.fingerprint(emptyList()))
    }

    @Test fun unicodeLabels_roundTrip() {
        val apps = listOf(
            "com.cjk" to "設定アプリ",
            "com.emoji" to "🎉 Party",
            "com.arabic" to "مرحبا بالعالم",
            "com.combining" to "Café",
            "com.escapes" to "Say \"hi\" \\ path\nnext line",
        )
        assertEquals(apps, BubbleExclusionsSnapshot.decode(BubbleExclusionsSnapshot.encode(apps)))
    }
}
