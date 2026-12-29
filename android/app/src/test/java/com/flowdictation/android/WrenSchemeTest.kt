package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class WrenSchemeTest {
    @Test
    fun wrenIsFirstAndDefaultAmongEightSchemes() {
        assertEquals("wren", WrenScheme.DEFAULT)
        assertEquals(
            listOf("wren", "kingfisher", "ink", "linen", "indigo", "iris", "slate", "pine"),
            WrenScheme.ALL.map { it.id },
        )
        assertEquals(
            listOf("Kingfisher", "Ink", "Linen", "Indigo", "Iris", "Slate", "Pine"),
            WrenScheme.ALL.drop(1).map { it.name },
        )
        assertEquals(Brand.NAME, WrenScheme.ALL.first().name)
    }

    @Test
    fun unknownAndRetiredValuesFallBackToWren() {
        assertEquals("wren", WrenScheme.resolve(null))
        assertEquals("wren", WrenScheme.resolve(""))
        assertEquals("wren", WrenScheme.resolve("wallpaper"))
        assertEquals("wren", WrenScheme.resolve("Kingfisher"))
        assertEquals("iris", WrenScheme.resolve("iris"))
        assertEquals(WrenScheme.spec("wren").overlay, WrenScheme.overlayFor("wallpaper"))
    }

    @Test
    fun everySchemeHasItsOwnOverlay() {
        val overlays = WrenScheme.ALL.map { it.overlay }
        assertEquals(overlays.size, overlays.toSet().size)
        assertNotEquals(WrenScheme.overlayFor("wren"), WrenScheme.overlayFor("ink"))
    }
}
