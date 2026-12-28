package com.evsuite.chargepilot

/**
 * Whether the phone's guidance leads home.
 *
 * MG4Link says how far, never where. Home is assumed only when the distance left fits the straight
 * line to it **and** the car has been closing in on it: leaving home, a service area ahead can be
 * as far as home is behind. Any doubt reads as "not home", which keeps the larger margin.
 */
internal class HomeGuess {

    private var anchorKm: Double? = null
    private var anchorStraightKm = 0.0
    private var lastKm: Double? = null

    /** What the driver said by tapping, until the guidance counts to somewhere else. */
    @Volatile private var said: Boolean? = null

    fun say(home: Boolean) {
        said = home
    }

    /**
     * @param km what the guidance says is left.
     * @param straightKm from the car to home as the crow flies, null when either is unknown.
     */
    fun update(km: Double, straightKm: Double?): Boolean {
        val last = lastKm
        lastKm = km
        if (last != null && km > last + NEW_DESTINATION_KM) said = null
        if (straightKm == null) {
            // Nothing to measure from once the position is back.
            anchorKm = null
            return said ?: false
        }
        val from = anchorKm?.takeUnless {
            last == null || km > last + NEW_DESTINATION_KM || km < last - JUMP_KM
        } ?: km.also {
            anchorKm = it
            anchorStraightKm = straightKm
        }
        val driven = from - km
        val fits = km >= straightKm - PLACE_ERROR_KM && km <= straightKm * MAX_DETOUR + PLACE_ERROR_KM
        val closing = driven >= MIN_DRIVEN_KM && anchorStraightKm - straightKm >= driven * MIN_CLOSING
        return said ?: (fits && closing)
    }

    private companion object {
        /** The guidance only counts down, a reroute aside. */
        const val NEW_DESTINATION_KM = 2.0
        const val JUMP_KM = 5.0

        /** The car's place is rounded to 0.01 degree, about a kilometre. */
        const val PLACE_ERROR_KM = 2.0

        /** Road over crow: 1.46 on the owner's longest known road. */
        const val MAX_DETOUR = 1.7
        const val MIN_DRIVEN_KM = 10.0
        const val MIN_CLOSING = 0.4
    }
}
