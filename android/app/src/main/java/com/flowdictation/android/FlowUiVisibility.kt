package com.flowdictation.android

/** Tracks whether any Flow screen is started, including transitions between Flow screens. */
internal class FlowUiVisibilityState {
    private var startedActivities = 0
    private val listeners = mutableSetOf<() -> Unit>()

    val isVisible: Boolean
        get() = startedActivities > 0

    fun activityStarted() {
        val wasVisible = isVisible
        startedActivities++
        if (!wasVisible) notifyListeners()
    }

    fun activityStopped() {
        if (startedActivities == 0) return
        startedActivities--
        if (!isVisible) notifyListeners()
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        listeners.toList().forEach { it() }
    }
}

/** Process-wide visibility shared by Flow activities and the dictation service. */
internal object FlowUiVisibility {
    private val state = FlowUiVisibilityState()

    val isVisible: Boolean
        get() = state.isVisible

    fun activityStarted() = state.activityStarted()
    fun activityStopped() = state.activityStopped()
    fun addListener(listener: () -> Unit) = state.addListener(listener)
    fun removeListener(listener: () -> Unit) = state.removeListener(listener)
}
