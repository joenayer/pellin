package com.flowdictation.android

/**
 * The product's display name for Kotlin copy. Its single source is `APP_NAME` in flow/brand.py
 * (shared with the desktop app); the Gradle build reads it into BuildConfig.APP_NAME and the
 * `app_name` resource. Internal identifiers (package, preference files, update asset names)
 * intentionally stay "flow".
 */
object Brand {
    val NAME: String get() = BuildConfig.APP_NAME

    /**
     * Where the privacy policy lives. The text is PRIVACY.md in the public
     * source repository; if the policy ever moves to its own page, this is
     * the one line to change.
     */
    const val PRIVACY_POLICY_URL = "https://github.com/joenayer/flow-dictation/blob/main/PRIVACY.md"
}
