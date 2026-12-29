package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatedNoticePolicyTest {
    @Test fun showsWhenPendingVersionMatchesInstalledVersion() {
        // GAP-5: the update the user asked for is the version now
        // running — the notice is owed.
        assertTrue(UpdatedNoticePolicy.shouldShow(pendingVersion = "2.3.15", installedVersion = "2.3.15"))
    }

    @Test fun doesNotShowWhenNoUpdateIsPending() {
        assertFalse(UpdatedNoticePolicy.shouldShow(pendingVersion = null, installedVersion = "2.3.15"))
        assertFalse(UpdatedNoticePolicy.shouldShow(pendingVersion = null, installedVersion = null))
    }

    @Test fun doesNotShowWhenPendingVersionDiffersFromInstalledVersion() {
        // The install failed, was cancelled, or a different version was
        // installed another way: no notice, and MainActivity clears the
        // stale flag so it cannot fire later.
        assertFalse(UpdatedNoticePolicy.shouldShow(pendingVersion = "2.3.15", installedVersion = "2.3.14"))
        assertFalse(UpdatedNoticePolicy.shouldShow(pendingVersion = "2.3.14", installedVersion = "2.3.15"))
    }

    @Test fun doesNotShowWhenInstalledVersionIsUnknown() {
        assertFalse(UpdatedNoticePolicy.shouldShow(pendingVersion = "2.3.15", installedVersion = null))
    }

    @Test fun prefsFileAndKeyMatchTheInstallFlow() {
        // The github flavour's updater writes the flag and MainActivity
        // reads it; both sides go through these constants, and the file
        // is the one the install flow already uses for its pending
        // confirmation intent — renaming either value would silently
        // break the notice.
        assertEquals("update_install_pending", UpdatedNoticePolicy.PREFS_FILE)
        assertEquals("pending_update_version", UpdatedNoticePolicy.KEY_PENDING_VERSION)
    }
}
