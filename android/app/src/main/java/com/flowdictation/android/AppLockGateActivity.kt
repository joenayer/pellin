package com.flowdictation.android

import android.app.KeyguardManager
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat

/**
 * The lock screen itself. It extends [AppCompatActivity] directly, not
 * FlowActivity: FlowActivity is where the gate is raised, and a gate
 * that gated itself would loop forever.
 *
 * Unlock is the phone's own prompt (biometric or screen lock), with the
 * app PIN as an alternative when one is set. There is deliberately no
 * back door: pressing Back closes the whole app rather than slipping
 * past the gate. Dictation is never behind this screen — the bubble
 * and accessibility typing are services, not screens, and stay live.
 */
class AppLockGateActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        gateShowing = true
        // No back door — deliberate. Back (button or gesture) leaves the
        // app entirely rather than returning to the screen the gate was
        // raised over. Registered on the dispatcher (the lint-clean,
        // gesture-aware replacement for an onBackPressed override).
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = finishAffinity()
        })
        prefs = Prefs(this)
        setContentView(R.layout.activity_app_lock_gate)

        val pinSet = prefs.appLockPinRecord.isNotEmpty()
        val systemAvailable = systemUnlockAvailable()
        val pinSection = findViewById<View>(R.id.gate_pin_section)
        val status = findViewById<TextView>(R.id.gate_status)
        val pinInput = findViewById<EditText>(R.id.gate_pin_input)

        findViewById<Button>(R.id.gate_system_unlock).apply {
            visibility = if (systemAvailable) View.VISIBLE else View.GONE
            setOnClickListener { showSystemPrompt() }
        }
        pinSection.visibility = if (pinSet) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.gate_pin_unlock).setOnClickListener {
            val pin = pinInput.text.toString()
            if (AppLockPin.verify(pin, prefs.appLockPinRecord)) {
                unlock()
            } else {
                status.text = "That PIN does not match. Try again."
                pinInput.text.clear()
            }
        }

        when {
            systemAvailable -> showSystemPrompt()
            pinSet -> status.text = "Enter your app PIN to unlock."
            else -> {
                // AppLockPolicy.canEnable exists to make this state
                // impossible; if a record was ever corrupted into it,
                // fail closed in the log and closed on screen too —
                // never wave the person through.
                Log.e(TAG, "App lock is on but nothing can verify an unlock; staying locked.")
                status.text = "This app is locked, and no unlock method is available on this phone."
            }
        }
    }

    override fun onDestroy() {
        gateShowing = false
        super.onDestroy()
    }

    /** True when the phone can verify its owner: a biometric, or a secure screen lock. */
    private fun systemUnlockAvailable(): Boolean {
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        if (BiometricManager.from(this).canAuthenticate(authenticators) ==
            BiometricManager.BIOMETRIC_SUCCESS
        ) return true
        // canAuthenticate with DEVICE_CREDENTIAL covers the screen lock
        // on current Android; the keyguard check keeps older devices
        // honest about whether a credential exists at all.
        val keyguard = getSystemService(KeyguardManager::class.java)
        return keyguard?.isDeviceSecure == true
    }

    private fun showSystemPrompt() {
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    unlock()
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    // The person cancelled or the prompt closed: the PIN
                    // stays offered, and Back still exits. Nothing to do.
                    findViewById<TextView>(R.id.gate_status).text =
                        "Use your fingerprint, face, or screen lock — or the app PIN if you set one."
                }
            },
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Pellin")
            .setSubtitle("Your history, voice notes and settings are behind the app lock.")
            // With a device credential allowed there is no separate
            // negative button — the credential IS the alternative.
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL,
            )
            .build()
        prompt.authenticate(info)
    }

    private fun unlock() {
        AppLockState.markUnlocked()
        finish()
    }

    companion object {
        private const val TAG = "AppLockGate"
        /** True while the gate is on screen, so FlowActivity never stacks a second one. */
        @Volatile var gateShowing: Boolean = false
    }
}
