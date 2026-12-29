package com.flowdictation.android

internal enum class BubbleAppearance(val label: String) {
    SOLID("Solid"), SOFT_TINT("Soft tint"), CLEAR("Clear"), AUTO_FADE("Auto fade");

    companion object {
        fun fromSaved(value: String?): BubbleAppearance =
            entries.firstOrNull { it.name == value } ?: SOFT_TINT
    }
}

internal enum class BubbleAppearanceState(val label: String) {
    IDLE("Idle"), LISTENING("Listening"), PAUSED("Paused"), WORKING("Working")
}

/** Opacity belongs to each fill, never to a view containing labels or symbols. */
internal data class BubbleAppearanceFills(
    val shell: Int,
    val done: Int,
    val core: Int,
    val solidBackings: Boolean = false,
)

internal object BubbleAppearancePolicy {
    fun resolve(appearance: BubbleAppearance, state: BubbleAppearanceState): BubbleAppearanceFills = when (appearance) {
        BubbleAppearance.SOLID -> BubbleAppearanceFills(100, 100, 100)
        BubbleAppearance.SOFT_TINT -> BubbleAppearanceFills(82, 88, 88)
        BubbleAppearance.CLEAR -> BubbleAppearanceFills(40, 35, 50, solidBackings = true)
        BubbleAppearance.AUTO_FADE -> when (state) {
            BubbleAppearanceState.IDLE -> BubbleAppearanceFills(45, 100, 60)
            BubbleAppearanceState.LISTENING -> BubbleAppearanceFills(94, 98, 96)
            BubbleAppearanceState.PAUSED -> BubbleAppearanceFills(62, 84, 72)
            BubbleAppearanceState.WORKING -> BubbleAppearanceFills(90, 100, 100)
        }
    }

    fun alpha(percent: Int): Int = (percent.coerceIn(0, 100) * 255 + 50) / 100
}
