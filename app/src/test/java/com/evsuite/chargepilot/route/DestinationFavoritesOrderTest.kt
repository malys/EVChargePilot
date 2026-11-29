package com.evsuite.chargepilot.route

import org.junit.Assert.assertEquals
import org.junit.Test

/** The driver's order, and what an older build's unordered favourites become in it. */
class DestinationFavoritesOrderTest {

    @Test
    fun `places keep the driver's order, unlisted ones after, alphabetical`() {
        assertEquals(
            listOf("Work", "Home", "alpha", "Beta"),
            DestinationFavorites.ordered(listOf("Beta", "Home", "alpha", "Work"), listOf("Work", "Gone", "Home")),
        )
    }

    @Test
    fun `a place moves one step and stops at either end`() {
        val list = listOf("A", "B", "C")
        assertEquals(listOf("B", "A", "C"), DestinationFavorites.moved(list, "B", -1))
        assertEquals(listOf("A", "C", "B"), DestinationFavorites.moved(list, "B", +1))
        assertEquals(list, DestinationFavorites.moved(list, "A", -1))
        assertEquals(list, DestinationFavorites.moved(list, "C", +1))
        assertEquals(list, DestinationFavorites.moved(list, "Z", +1))
    }
}
