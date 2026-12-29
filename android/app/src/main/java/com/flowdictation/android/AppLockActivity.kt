package com.flowdictation.android

import android.app.KeyguardManager
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.biometric.BiometricManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * The app lock's own settings page: the switch, how long the app may sit
 * in the background before it locks again, and the optional app PIN.
 *
 * The switch can only turn on when something can open the lock again —
 * the phone's own unlock, or a PIN set right here (see
 * [AppLockPolicy.canEnable]). The recovery copy on this page is honest
 * on purpose: a forgotten PIN with no system unlock has no reset,
 * because nothing about the lock ever leaves the phone.
 */
class AppLockActivity : FlowActivity() {
    private lateinit var prefs: Prefs
    private var updatingSwitch = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_app_lock)
        applyInsets()
        prefs = Prefs(this)
        findViewById<Button>(R.id.app_lock_back).setOnClickListener { finish() }

        val lockSwitch = findViewById<SwitchMaterial>(R.id.app_lock_switch)
        lockSwitch.isChecked = prefs.appLockEnabled
        lockSwitch.setOnCheckedChangeListener { _, checked ->
            if (updatingSwitch) return@setOnCheckedChangeListener
            if (!checked) {
                prefs.appLockEnabled = false
                refresh()
                return@setOnCheckedChangeListener
            }
            if (AppLockPolicy.canEnable(systemUnlockAvailable(), prefs.appLockPinRecord.isNotEmpty())) {
                prefs.appLockEnabled = true
                // Turning the lock on from its own page must not gate
                // the person mid-setup: this visit counts as unlocked.
                AppLockState.markUnlocked()
            } else {
                // Nothing can open the lock yet: keep it off and walk
                // the person straight to setting the PIN that makes it
                // safe to turn on.
                updatingSwitch = true
                lockSwitch.isChecked = false
                updatingSwitch = false
                message("Set an app PIN first — this phone has no screen lock Pellin can use.")
                promptSetPin()
            }
            refresh()
        }

        findViewById<Button>(R.id.app_lock_timeout).setOnClickListener {
            val labels = AppLockPolicy.TIMEOUT_OPTIONS_SECONDS.map { timeoutLabel(it) }.toTypedArray()
            MaterialAlertDialogBuilder(this).setTitle("Lock after")
                .setSingleChoiceItems(
                    labels,
                    AppLockPolicy.TIMEOUT_OPTIONS_SECONDS.indexOf(prefs.appLockTimeoutSeconds),
                ) { dialog, index ->
                    prefs.appLockTimeoutSeconds = AppLockPolicy.TIMEOUT_OPTIONS_SECONDS[index]
                    refresh()
                    dialog.dismiss()
                }.setNegativeButton("Cancel", null).show()
        }
        findViewById<Button>(R.id.app_lock_pin_set).setOnClickListener { promptSetPin() }
        findViewById<Button>(R.id.app_lock_pin_remove).setOnClickListener { promptRemovePin() }
        refresh()
    }

    private fun refresh() {
        findViewById<TextView>(R.id.app_lock_status).text = when {
            !prefs.appLockEnabled -> "The app lock is off. Your screens open as they always have."
            systemUnlockAvailable() -> "The app lock is on. Unlock with your fingerprint, face or screen lock" +
                if (prefs.appLockPinRecord.isNotEmpty()) ", or your app PIN." else "."
            else -> "The app lock is on. Unlock with your app PIN."
        }
        findViewById<Button>(R.id.app_lock_timeout).text =
            "Lock after ${timeoutLabel(prefs.appLockTimeoutSeconds)}"
        val pinSet = prefs.appLockPinRecord.isNotEmpty()
        findViewById<Button>(R.id.app_lock_pin_set).text = if (pinSet) "Change app PIN" else "Set an app PIN"
        findViewById<Button>(R.id.app_lock_pin_remove).visibility = if (pinSet) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.app_lock_pin_status).text =
            if (pinSet) "An app PIN is set. It works as an alternative to the system unlock."
            else "No app PIN. Optional — the system unlock above is enough on its own."
    }

    private fun timeoutLabel(seconds: Int): String = when (seconds) {
        0 -> "leaving the app"
        60 -> "1 minute away"
        300 -> "5 minutes away"
        900 -> "15 minutes away"
        else -> "$seconds seconds away"
    }

    /** True when the phone can verify its owner: a biometric, or a secure screen lock. */
    private fun systemUnlockAvailable(): Boolean {
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        if (BiometricManager.from(this).canAuthenticate(authenticators) ==
            BiometricManager.BIOMETRIC_SUCCESS
        ) return true
        val keyguard = getSystemService(KeyguardManager::class.java)
        return keyguard?.isDeviceSecure == true
    }

    private fun pinInput(): EditText = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        hint = "4–8 digits"
        setPadding(64, 24, 64, 8)
    }

    private fun promptSetPin() {
        val input = pinInput()
        MaterialAlertDialogBuilder(this)
            .setTitle(if (prefs.appLockPinRecord.isEmpty()) "Set an app PIN" else "Change app PIN")
            .setMessage("The PIN is an alternative way past the app lock. It never leaves this phone.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val pin = input.text.toString()
                if (!AppLockPin.isValidPin(pin)) {
                    message("A PIN is 4 to 8 digits.")
                    return@setPositiveButton
                }
                promptConfirmPin(pin)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptConfirmPin(pin: String) {
        val input = pinInput()
        MaterialAlertDialogBuilder(this)
            .setTitle("Enter the PIN again")
            .setView(input)
            .setPositiveButton("Save PIN") { _, _ ->
                if (input.text.toString() != pin) {
                    message("The two PINs did not match. Nothing was saved.")
                    return@setPositiveButton
                }
                prefs.appLockPinRecord = AppLockPin.createRecord(pin)
                message("App PIN saved.")
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptRemovePin() {
        if (prefs.appLockEnabled && !systemUnlockAvailable()) {
            // Removing the only way back in while the lock is on would
            // strand the person; refuse plainly instead.
            message("Turn the app lock off first — without a PIN or a system unlock there is no way back in.")
            return
        }
        val input = pinInput()
        MaterialAlertDialogBuilder(this)
            .setTitle("Remove app PIN")
            .setMessage("Enter the current PIN to remove it.")
            .setView(input)
            .setPositiveButton("Remove") { _, _ ->
                if (AppLockPin.verify(input.text.toString(), prefs.appLockPinRecord)) {
                    prefs.appLockPinRecord = ""
                    message("App PIN removed.")
                } else {
                    message("That PIN does not match. The PIN was not removed.")
                }
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    companion object {
        /** Shown on the page itself; named here so the wording has one home. */
        const val RECOVERY_COPY: String =
            "If you forget your PIN and system unlock is unavailable, the only way back in is " +
                "clearing the app's data or reinstalling, which erases your on-phone history and " +
                "settings. Nothing is sent anywhere, so nobody can reset it for you."
    }
}
