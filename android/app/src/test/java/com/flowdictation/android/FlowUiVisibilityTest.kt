package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowUiVisibilityTest {
    @Test
    fun overlappingFlowScreensStayVisibleUntilTheLastScreenStops() {
        val visibility = FlowUiVisibilityState()
        val changes = mutableListOf<Boolean>()
        visibility.addListener { changes.add(visibility.isVisible) }

        visibility.activityStarted()
        visibility.activityStarted()
        visibility.activityStopped()

        assertTrue(visibility.isVisible)
        assertEquals(listOf(true), changes)

        visibility.activityStopped()

        assertFalse(visibility.isVisible)
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun reentryNotifiesOnlyAtVisibilityBoundaries() {
        val visibility = FlowUiVisibilityState()
        var notifications = 0
        visibility.addListener { notifications++ }

        visibility.activityStarted()
        visibility.activityStopped()
        visibility.activityStarted()

        assertTrue(visibility.isVisible)
        assertEquals(3, notifications)
    }

    @Test
    fun extraStopDoesNotUnderflowOrSendAnotherHiddenNotification() {
        val visibility = FlowUiVisibilityState()
        val changes = mutableListOf<Boolean>()
        visibility.addListener { changes.add(visibility.isVisible) }

        visibility.activityStopped()
        visibility.activityStarted()
        visibility.activityStopped()
        visibility.activityStopped()
        visibility.activityStarted()

        assertTrue(visibility.isVisible)
        assertEquals(listOf(true, false, true), changes)
    }
}
