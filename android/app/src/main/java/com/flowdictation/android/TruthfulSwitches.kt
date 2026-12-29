package com.flowdictation.android

/**
 * G5/G6 (Round 15, Stream G): the Day-10 #2 truthful-switch pattern,
 * generalized. [AutomaticTypingPresentation] made one switch honest —
 * displayed = preference AND live capability, decided by one pure
 * presentation object, and display logic never rewrites the stored
 * preference. These are the same shape for the other switches whose
 * truth depends on something outside the preference store:
 *
 *  - the floating-microphone (bubble) switch vs the overlay
 *    permission, including the reason Stream A records when the
 *    service disables the bubble after a permission loss
 *    (Prefs key `bubble_disabled_reason`, value
 *    [BubbleSwitchPresentation.REASON_OVERLAY_PERMISSION_REMOVED] —
 *    the key lands with integration; this object only reads the
 *    value it is handed), and
 *  - any model/capability-dependent switch (live preview vs a model
 *    that can preview, "Only my voice" vs voice checking existing)
 *    vs the capability actually being available.
 *
 * Pure: inputs in, presentation out, no Prefs writes anywhere.
 */
object BubbleSwitchPresentation {

    /** Value of the `bubble_disabled_reason` Prefs key (Stream A / integration). */
    const val REASON_OVERLAY_PERMISSION_REMOVED = "overlay_permission_removed"

    enum class Status { ON, OFF, OFF_OVERLAY_MISSING, OFF_PERMISSION_REMOVED }

    data class Input(
        val prefEnabled: Boolean,
        val overlayGranted: Boolean,
        /** The recorded reason the bubble was last disabled, if any. */
        val disabledReason: String? = null,
    )

    data class Presentation(
        /** The switch as displayed: the live truth, not the stored wish. */
        val switchChecked: Boolean,
        val status: Status,
        /** Why the switch is off, in plain words; null when there is nothing to explain. */
        val reasonText: String?,
        /** The action that fixes the off state; null when no fix applies. */
        val fixActionLabel: String?,
    )

    fun present(input: Input): Presentation = when {
        // The permission was removed and the service recorded why:
        // the row explains itself and names the fix (G6).
        !input.prefEnabled && input.disabledReason == REASON_OVERLAY_PERMISSION_REMOVED ->
            Presentation(
                switchChecked = false,
                status = Status.OFF_PERMISSION_REMOVED,
                reasonText = "Off — overlay permission was removed",
                fixActionLabel = "Allow floating microphone",
            )
        !input.prefEnabled ->
            Presentation(
                switchChecked = false,
                status = Status.OFF,
                reasonText = null,
                fixActionLabel = null,
            )
        // The stored choice is on but the bubble cannot be shown:
        // the switch shows the truth and the row says what is missing.
        !input.overlayGranted ->
            Presentation(
                switchChecked = false,
                status = Status.OFF_OVERLAY_MISSING,
                reasonText = "On, but Pellin cannot show the floating microphone: " +
                    "allow it to appear on top of other apps.",
                fixActionLabel = "Allow floating microphone",
            )
        else ->
            Presentation(
                switchChecked = true,
                status = Status.ON,
                reasonText = null,
                fixActionLabel = null,
            )
    }
}

/**
 * A switch whose feature needs a live capability the preference
 * cannot know about (a model feature, voice checking). Same rule:
 * displayed = preference AND capability; the stored preference is
 * never rewritten by display logic; when the two disagree the row
 * shows a note instead of a silent lie.
 */
object CapabilitySwitchPresentation {

    enum class Status { ON, OFF, OFF_CAPABILITY_MISSING }

    data class Input(
        val prefEnabled: Boolean,
        val capabilityAvailable: Boolean,
    )

    data class Presentation(
        val switchChecked: Boolean,
        val status: Status,
        /** True when the stored choice is on but the capability is not there: say so. */
        val showCapabilityNote: Boolean,
    )

    fun present(input: Input): Presentation {
        val missing = input.prefEnabled && !input.capabilityAvailable
        return Presentation(
            switchChecked = input.prefEnabled && input.capabilityAvailable,
            status = when {
                !input.prefEnabled -> Status.OFF
                missing -> Status.OFF_CAPABILITY_MISSING
                else -> Status.ON
            },
            showCapabilityNote = missing,
        )
    }
}
