package com.flowdictation.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast

/** Receives PackageInstaller outcomes, including Android's confirmation prompt when required. */
class UpdateInstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmation = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmation != null) {
                    UpdateInstallActivity.handlePendingUserAction(context, confirmation)
                } else {
                    val message = "Android could not open the install prompt."
                    // GAP-5: a terminal non-success outcome clears the
                    // pending-update flag.
                    UpdateInstallActivity.clearPendingUpdateVersion(context)
                    UpdateInstallActivity.handleInstallFinished(context, message)
                    show(context, message)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                UpdateInstallActivity.handleInstallFinished(context, "${Brand.NAME} update installed.")
                show(context, "${Brand.NAME} update installed.")
            }
            else -> {
                val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                val message = when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_FAILURE_BLOCKED -> "Android blocked this update. Check the install permission and try again."
                    // Android refuses to let the app update itself when the installed
                    // copy's original install source is unknown — the case when the
                    // first copy was sideloaded from a shared file (e.g. WhatsApp).
                    // The raw system text ("INSTALL_FAILED_ABORTED: Self update is
                    // blocked by unknown source package") is not user language; the
                    // way out is one install through the system installer, which
                    // the browser download provides.
                    PackageInstaller.STATUS_FAILURE_ABORTED ->
                        if (detail?.contains("Self update is blocked", ignoreCase = true) == true) {
                            "Android blocked the in-app update because of how ${Brand.NAME} was " +
                                "originally installed on this phone. To update, open Settings, tap " +
                                "Check for updates, copy the download link it shows into your " +
                                "browser, and open the downloaded file. Your settings and " +
                                "history are kept."
                        } else {
                            "The update was cancelled before it could finish installing."
                        }
                    PackageInstaller.STATUS_FAILURE_CONFLICT -> "Android could not replace this app. The update may use a different signing key."
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "This update is not compatible with this phone."
                    PackageInstaller.STATUS_FAILURE_INVALID -> "Android could not read this update file."
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "There is not enough phone storage to install the update."
                    else -> detail?.takeIf { it.isNotBlank() } ?: "The update was not installed."
                }
                // GAP-5: a failed or cancelled install clears the
                // pending-update flag. The success branch above does not:
                // MainActivity clears it when the notice shows.
                UpdateInstallActivity.clearPendingUpdateVersion(context)
                UpdateInstallActivity.handleInstallFinished(context, message)
                show(context, message)
            }
        }
    }

    private fun show(context: Context, message: String) {
        Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
    }
}
