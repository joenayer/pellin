package com.flowdictation.android

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * Settings › Sound and touch (Round 5): hold-to-talk, quiet-voice boost,
 * voice-detection sensitivity, and "Only my voice" with its profile
 * status and delete. Same Prefs keys, same wiring.
 */
class SettingsSoundActivity : FlowActivity() {
    private lateinit var prefs: Prefs
    private var onlyMyVoiceSwitch: SwitchMaterial? = null
    private var voiceProfileStatus: TextView? = null
    private var deleteVoiceProfileButton: Button? = null
    private var updatingOnlyMyVoice = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.settings_page_sound)
        applyInsets()
        prefs = Prefs(this)
        wireExplanationButtons()
        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        findViewById<SwitchMaterial>(R.id.hold_switch).apply {
            isChecked = prefs.holdToTalk
            setOnCheckedChangeListener { _, checked -> prefs.holdToTalk = checked }
        }
        findViewById<SwitchMaterial>(R.id.boost_quiet_switch).apply {
            isChecked = prefs.boostQuietVoice
            setOnCheckedChangeListener { _, checked ->
                prefs.boostQuietVoice = checked
            }
        }
        findViewById<SwitchMaterial>(R.id.sensitive_vad_switch).apply {
            isChecked = prefs.sensitiveVad
            setOnCheckedChangeListener { _, checked -> prefs.sensitiveVad = checked }
        }
        bindOnlyMyVoiceSettings()
        bindDictationFeedbackSettings()
    }

    /**
     * Stream E (E5): the "Dictation feedback" section — Dictation sounds
     * (default ON, D-M3), Vibration (default ON, follows D-M3), "Play
     * sounds even on silent" (default OFF, E8), and one Preview button
     * per earcon so the tones can be heard in place. Previews play
     * through [EarconPlayer.preview]: the explicit tap is the consent,
     * so ringer gates do not apply, but the in-call gate still does.
     */
    private fun bindDictationFeedbackSettings() {
        val player = EarconPlayer(this)
        findViewById<SwitchMaterial>(R.id.dictation_sounds_switch).apply {
            isChecked = prefs.dictationSoundsEnabled
            setOnCheckedChangeListener { _, checked -> prefs.dictationSoundsEnabled = checked }
        }
        findViewById<SwitchMaterial>(R.id.dictation_vibration_switch).apply {
            isChecked = prefs.dictationVibrationEnabled
            setOnCheckedChangeListener { _, checked -> prefs.dictationVibrationEnabled = checked }
        }
        findViewById<SwitchMaterial>(R.id.dictation_sounds_on_silent_switch).apply {
            isChecked = prefs.dictationSoundsOnSilent
            setOnCheckedChangeListener { _, checked -> prefs.dictationSoundsOnSilent = checked }
        }
        findViewById<Button>(R.id.dictation_sounds_info).setOnClickListener {
            showExplanation(getString(R.string.dictation_sounds), getString(R.string.dictation_sounds_help))
        }
        findViewById<Button>(R.id.dictation_preview_begin).setOnClickListener {
            player.preview(Earcon.BEGIN)
        }
        findViewById<Button>(R.id.dictation_preview_delivered).setOnClickListener {
            player.preview(Earcon.END_DELIVERED)
        }
        findViewById<Button>(R.id.dictation_preview_held).setOnClickListener {
            player.preview(Earcon.END_HELD)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshVoiceSeparation()
    }

    /** Wires this page's ⓘ buttons to the shared explanation dialog (I-009). */
    private fun wireExplanationButtons() {
        fun wire(id: Int, title: String, body: String) {
            findViewById<Button>(id).setOnClickListener { showExplanation(title, body) }
        }
        wire(R.id.hold_info, "Hold the record button to talk", getString(R.string.hold_help))
        wire(R.id.boost_quiet_info, getString(R.string.boost_quiet),
            getString(R.string.boost_quiet_explanation))
        wire(R.id.sensitive_vad_info, getString(R.string.sensitive_vad),
            getString(R.string.sensitive_vad_explanation))
    }

    /**
     * "Only my voice" (voice separation, conservative v1): the rows are
     * real layout on this page; this only binds them. The switch writes
     * [Prefs.onlyMyVoice] (default off). The status line always says
     * plainly whether filtering can actually happen: the shipped
     * verifier is a placeholder (see VoiceVerifier), so until a real
     * voice check and a saved profile are both in place the status
     * promises that dictation works as usual — because it does.
     */
    private fun bindOnlyMyVoiceSettings() {
        val switch = findViewById<SwitchMaterial>(R.id.only_my_voice_switch)
        switch.setOnCheckedChangeListener { _, checked ->
            if (!updatingOnlyMyVoice) {
                prefs.onlyMyVoice = checked
                refreshVoiceSeparation()
            }
        }
        onlyMyVoiceSwitch = switch
        // The ⓘ beside the switch carries the static help (I-016, verbatim).
        // The live status line and the Delete profile button below stay
        // visible exactly as before.
        findViewById<Button>(R.id.only_my_voice_info).setOnClickListener {
            showExplanation(getString(R.string.only_my_voice),
                getString(R.string.only_my_voice_help))
        }
        voiceProfileStatus = findViewById(R.id.only_my_voice_status)
        deleteVoiceProfileButton = findViewById<Button>(R.id.delete_voice_profile).apply {
            setOnClickListener { confirmDeleteVoiceProfile() }
        }
        refreshVoiceSeparation()
    }

    /** Syncs the "Only my voice" rows with Prefs and the stored profile. */
    private fun refreshVoiceSeparation() {
        val switch = onlyMyVoiceSwitch ?: return
        updatingOnlyMyVoice = true
        switch.isChecked = prefs.onlyMyVoice
        updatingOnlyMyVoice = false
        // The store is the truth; the Prefs flag is only its Settings-side record.
        val hasProfile = VoiceProfileStore(this).hasProfile()
        if (prefs.voiceProfileEnrolled != hasProfile) prefs.voiceProfileEnrolled = hasProfile
        voiceProfileStatus?.setText(
            when {
                !prefs.onlyMyVoice -> R.string.only_my_voice_off
                !hasProfile -> R.string.only_my_voice_no_profile
                !VoiceVerificationFactory.create().isRealCheck -> R.string.only_my_voice_not_available
                else -> R.string.only_my_voice_active
            },
        )
        deleteVoiceProfileButton?.visibility = if (hasProfile) View.VISIBLE else View.GONE
    }

    /** Delete voice profile: same confirm pattern as Delete all history. */
    private fun confirmDeleteVoiceProfile() {
        MaterialAlertDialogBuilder(this).setTitle(R.string.only_my_voice_delete_title)
            .setMessage(R.string.only_my_voice_delete_message)
            .setNegativeButton(R.string.only_my_voice_delete_keep, null)
            .setPositiveButton(R.string.only_my_voice_delete_confirm) { _, _ ->
                if (VoiceProfileStore(this).delete()) {
                    prefs.voiceProfileEnrolled = false
                    message(getString(R.string.only_my_voice_deleted))
                } else message(getString(R.string.only_my_voice_delete_failed))
                refreshVoiceSeparation()
            }.show().emphasize(android.content.DialogInterface.BUTTON_NEGATIVE)
    }
}
