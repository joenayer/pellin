package com.flowdictation.android

/**
 * The consent gate on developer diagnostics (Settings → Developer →
 * "Bubble diagnostics (developer)"). Turning the switch on starts
 * recording extra diagnostics about how the app behaves, so before it
 * takes effect the person is told what is recorded — features used,
 * which app was dictated into, crashes and failures; never dictation or
 * audio — and that nothing is ever sent on its own: sharing is a
 * separate, deliberate tap (Share diagnostics, Report a Bug). Their
 * answer is kept in [Prefs.devDiagnosticsConsent].
 *
 * Turning the switch off never needs the prompt: it stops recording
 * and clears what was kept. Neither does turning it back on once
 * consent was given — the dialog already explained what is recorded,
 * and the switch itself is the person's continuing choice.
 */
object DevDiagnosticsConsentPolicy {
    /** True when flipping the switch must show the consent dialog first. */
    fun needsPrompt(turningOn: Boolean, consentGiven: Boolean): Boolean =
        turningOn && !consentGiven
}

/**
 * Which diagnostics-only rows Settings shows (Batch B, I-030): the
 * developer timing lines in About ("Model load time…", "Stop-to-text
 * time…") are instrumentation, so they are visible only while developer
 * diagnostics are on — the same gate [SettingsActivity.refreshDiagnostics]
 * already applies to the trace, Clear and Share rows. The values keep
 * updating either way; only the visibility changes.
 */
object DiagnosticsVisibilityPolicy {
    /** True when the About timing lines should be VISIBLE rather than GONE. */
    fun timingLinesVisible(devDiagnosticsEnabled: Boolean): Boolean = devDiagnosticsEnabled
}
