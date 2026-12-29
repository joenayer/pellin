package com.flowdictation.android

import android.app.Activity
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * The "update available" offer, shared by Settings › About's manual
 * check (which builds its own dialog around [contentView], unchanged)
 * and MainActivity's automatic-check pop-up ([show]). One body, one
 * install entry point ([AppUpdater.downloadAndInstall]), so the two
 * surfaces can never drift apart.
 */
object UpdateOfferDialog {

    /**
     * The dialog's body: the install note, then the download link in a
     * copy-paste box (Joel, Oct 20, 2026: no "open in browser" button —
     * the user copies the link and pastes it into their browser, the
     * flow that works reliably on Galaxy phones, where tapping download
     * links inside apps can strand the download in a stuck hand-off).
     */
    fun contentView(activity: Activity, update: AppUpdater.UpdateInfo): LinearLayout {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(TextView(activity).apply {
                setTextAppearance(R.style.Wren_Body)
                text = "Approve installation on your phone after download. Your history " +
                    "and settings are kept.\n\nOr copy this link and open it in your " +
                    "browser — on some phones the browser's own download works better:"
            })
            addView(TextView(activity).apply {
                setTextAppearance(R.style.Wren_Meta)
                typeface = android.graphics.Typeface.MONOSPACE
                text = update.assetUrl
                setTextIsSelectable(true)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setBackgroundResource(R.drawable.link_box)
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) })
        }
    }

    /**
     * The pop-up form of the offer, for the automatic check: the same
     * title and body as About's dialog, "Later" reporting through
     * [onLater] (the caller snoozes the version), and "Download and
     * install" running the updater's install flow with progress in a
     * follow-up dialog (About shows progress on its button; a pop-up
     * has no button to borrow). Ready/Failed outcomes surface through
     * [showMessage], exactly as About surfaces them; Started needs no
     * message — the install flow owns the screen from there.
     */
    fun show(
        activity: Activity,
        updater: AppUpdater,
        update: AppUpdater.UpdateInfo,
        onLater: () -> Unit,
        onDismiss: () -> Unit,
        showMessage: (String) -> Unit,
    ) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("${Brand.NAME} ${update.versionName} is available")
            .setView(contentView(activity, update))
            .setNegativeButton("Later") { _, _ -> onLater() }
            .setPositiveButton("Download and install") { _, _ ->
                val progress = MaterialAlertDialogBuilder(activity)
                    .setTitle("Downloading update…")
                    .setMessage("Downloading update…")
                    .setCancelable(false)
                    .create()
                progress.show()
                updater.downloadAndInstall(
                    activity,
                    update,
                    onProgress = { done, total ->
                        if (progress.isShowing) {
                            progress.setMessage(
                                if (total > 0) "Downloading ${done * 100 / total}%"
                                else "Downloading update…",
                            )
                        }
                    },
                ) { install ->
                    if (progress.isShowing) progress.dismiss()
                    if (activity.isFinishing || activity.isDestroyed) return@downloadAndInstall
                    when (install) {
                        is AppUpdater.InstallResult.Failed -> showMessage(install.message)
                        is AppUpdater.InstallResult.Ready -> showMessage(install.message)
                        AppUpdater.InstallResult.Started -> Unit
                    }
                }
            }
            .setOnDismissListener { onDismiss() }
            .show()
    }
}
