package com.evsuite.chargepilot

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** MG4Link declares geo: and drops it; it is never reported as having taken the destination. */
class MapAppsTest {

    @Test
    fun `the Android Auto split follows the driver to MG4 Navigator and back`() {
        val maps = listOf(MapApps.MG4LINK_PACKAGE, "com.telenav.app.arp")
        val navigator = listOf("com.telenav.app.arp/com.telenav.arp.module.map.MainActivity")
        org.junit.Assert.assertEquals(
            "com.telenav.app.arp", MapApps.followedMap(navigator, MapApps.MG4LINK_PACKAGE, maps),
        )
        org.junit.Assert.assertEquals(
            MapApps.MG4LINK_PACKAGE,
            MapApps.followedMap(listOf("${MapApps.MG4LINK_PACKAGE}/x.Main"), "com.telenav.app.arp", maps),
        )
        // Anything else on top, or no answer, keeps the current map: the window just hides.
        org.junit.Assert.assertEquals(
            MapApps.MG4LINK_PACKAGE, MapApps.followedMap(listOf("com.android.camera/.C"), MapApps.MG4LINK_PACKAGE, maps),
        )
        org.junit.Assert.assertEquals(MapApps.MG4LINK_PACKAGE, MapApps.followedMap(null, MapApps.MG4LINK_PACKAGE, maps))
        // Armed beside Navigator alone, MG4Link coming up is not followed.
        org.junit.Assert.assertEquals(
            "com.telenav.app.arp",
            MapApps.followedMap(listOf("${MapApps.MG4LINK_PACKAGE}/x.Main"), "com.telenav.app.arp", emptyList()),
        )
    }

    @Test
    fun `a geo intent that lands on MG4Link carries no destination`() {
        assertFalse(MapApps.takesDestination(MapApps.MG4LINK_PACKAGE))
        assertFalse(MapApps.takesDestination(null))
        assertTrue(MapApps.takesDestination("com.google.android.apps.maps"))
    }

    @Test
    fun `MG4Link is told from the car's own AllGo app by its class`() {
        assertTrue(MapApps.isMg4Link("com.andrerinas.openheadunit.main.MainActivity"))
        assertFalse(MapApps.isMg4Link("com.allgo.app.androidauto.MainActivity"))
        assertFalse(MapApps.isMg4Link(null))
    }

    @Test
    fun `the phone is looked for in the head unit's client roles`() {
        // HEADSET_CLIENT and A2DP_SINK: the only roles a phone links to the car in.
        assertTrue(16 in MapApps.PHONE_PROFILES)
        assertTrue(11 in MapApps.PHONE_PROFILES)
    }
}
