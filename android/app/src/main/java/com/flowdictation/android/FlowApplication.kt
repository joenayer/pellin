package com.flowdictation.android

import android.app.Application

/**
 * Gives the application context the app theme. Android applies the manifest theme to activities
 * only; a plain application or service context keeps the device default, which has none of the
 * ?attr/wren* colour roles that every Wren style now uses. The bubble, its caption and the
 * notification are built from the application context, so it carries Theme.Flow plus the saved
 * colour scheme (re-applied by WrenScheme.applyToApplication when the scheme changes).
 */
class FlowApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // ADR-005: never read credential-encrypted Prefs if the process starts before
        // the user unlocks storage; default theme applies until unlock.
        if (PellinServiceReviver.isUserUnlockedFailClosed(this)) {
            WrenScheme.applyToApplication(this)
        }
        // The app lock counts background time from the moment every
        // screen has stopped; that stamp is kept from process start.
        AppLockState.install()
    }
}
