package com.evsuite.chargepilot.route

import android.content.Context
import java.util.Locale

/**
 * Destinations the driver has saved, so a place searched once can be routed to again without
 * retyping it on this head unit's keyboard.
 *
 * There is no MG4 Navigator list to sync with: CP-056's drive on SWI68 found no activity on
 * this head unit declaring a navigation intent, and EVTasker's own [com.evsuite.tasker.store]
 * package records the same finding — the SAIC map app publishes no provider and no intent for
 * its favourites, so there is nothing to read or write. This is EVChargePilot's own list, the
 * same shape EVTasker keeps one of, made portable by
 * [com.evsuite.chargepilot.SettingsTransfer]: one stick, one file, every setting together.
 *
 * Plain preferences, unlike [RoutingCredentials]: a saved address is not a secret the way an
 * API key is. Stored as `label` -> "longitude,latitude", the coordinate order [OrsGeocode.Place]
 * already returns, so nothing here re-encodes what the geocoder handed back.
 */
object DestinationFavorites {

    private const val PREFS = "chargepilot_destination_favorites"

    /** The driver's order, one label per line, kept apart so [PREFS] stays label -> place. */
    private const val ORDER_PREFS = "chargepilot_destination_favorites_order"
    private const val KEY_ORDER = "order"
    private const val KEY_HOME = "home"

    /** A place searched again lands near the saved one, not on it. */
    private const val HOME_RADIUS_KM = 0.3

    /** The file format's cap, so what a stick can carry and what this can hold are one number. */
    const val MAX_FAVORITES = RoutingConfig.MAX_DESTINATIONS

    /**
     * Every saved place in the driver's order ([move]); a place with no position in it (saved by
     * an older build, or imported) comes after, alphabetical, so the list never reorders itself.
     */
    fun all(context: Context): List<OrsGeocode.Place> {
        val byLabel = prefs(context).all
            .mapNotNull { (label, value) -> (value as? String)?.let { parse(label, it) } }
            .associateBy { it.label }
        return ordered(byLabel.keys, order(context)).mapNotNull(byLabel::get)
    }

    /**
     * Saves [place] under its own label, replacing an earlier favourite of that label.
     *
     * @return false when the label is blank, or the list is already full and this label is new.
     */
    fun save(context: Context, place: OrsGeocode.Place): Boolean {
        val label = place.label.trim()
        if (label.isEmpty()) return false
        val prefs = prefs(context)
        if (!prefs.contains(label) && prefs.all.size >= MAX_FAVORITES) return false
        prefs.edit().putString(label, format(place)).apply()
        if (label !in order(context)) writeOrder(context, order(context) + label)
        return true
    }

    /** The place the driver marked as home, where a low arrival is fine; null when none is. */
    fun home(context: Context): OrsGeocode.Place? {
        val label = orderPrefs(context).getString(KEY_HOME, null) ?: return null
        return prefs(context).getString(label, null)?.let { parse(label, it) }
    }

    /** Marks [label] as home in place of any other, or with null marks none. */
    fun setHome(context: Context, label: String?) {
        orderPrefs(context).edit().putString(KEY_HOME, label).apply()
    }

    fun isHome(context: Context, place: OrsGeocode.Place): Boolean = home(context)?.let {
        RouteGeometry.distanceKm(it.longitude, it.latitude, place.longitude, place.latitude) <= HOME_RADIUS_KM
    } ?: false

    fun remove(context: Context, label: String) {
        if (home(context)?.label == label) setHome(context, null)
        prefs(context).edit().remove(label).apply()
        writeOrder(context, order(context) - label)
    }

    /**
     * Gives the place saved as [from] the label [to], keeping its position in the list.
     *
     * @return false when [to] is blank, [from] is not saved, or another place already has [to].
     */
    fun rename(context: Context, from: String, to: String): Boolean {
        val label = to.trim()
        if (label.isEmpty()) return false
        if (label == from) return true
        val prefs = prefs(context)
        val value = prefs.getString(from, null) ?: return false
        if (prefs.contains(label)) return false
        val current = all(context).map { it.label }
        val wasHome = home(context)?.label == from
        prefs.edit().remove(from).putString(label, value).apply()
        writeOrder(context, current.map { if (it == from) label else it })
        if (wasHome) setHome(context, label)
        return true
    }

    /** Moves [label] one place up ([delta] -1) or down (+1); nothing at either end. */
    fun move(context: Context, label: String, delta: Int) {
        writeOrder(context, moved(all(context).map { it.label }, label, delta))
    }

    /** [labels] in [order], the ones it does not list after, alphabetical. */
    internal fun ordered(labels: Collection<String>, order: List<String>): List<String> {
        val position = order.withIndex().associate { (index, label) -> label to index }
        return labels.sortedWith(
            compareBy<String> { position[it] ?: Int.MAX_VALUE }.thenBy { it.lowercase(Locale.US) },
        )
    }

    internal fun moved(labels: List<String>, label: String, delta: Int): List<String> {
        val from = labels.indexOf(label)
        val to = from + delta
        if (from < 0 || to !in labels.indices) return labels
        return labels.toMutableList().apply { add(to, removeAt(from)) }
    }

    private fun order(context: Context): List<String> =
        orderPrefs(context).getString(KEY_ORDER, null)?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()

    private fun writeOrder(context: Context, labels: List<String>) {
        orderPrefs(context).edit().putString(KEY_ORDER, labels.distinct().joinToString("\n")).apply()
    }

    private fun orderPrefs(context: Context) = context.getSharedPreferences(ORDER_PREFS, Context.MODE_PRIVATE)

    fun isSaved(context: Context, label: String): Boolean = prefs(context).contains(label)

    private fun format(place: OrsGeocode.Place) = "${place.longitude},${place.latitude}"

    /**
     * Through [RoutingConfig.place], the same gate every other door to a destination goes
     * through. Reading is a trust boundary too: what [save] wrote was checked, but a preferences
     * file survives a downgrade, a restore and a hand edit, and a pair of numbers that is not a
     * place on Earth must not become a route origin because it was already on disk.
     */
    private fun parse(label: String, value: String): OrsGeocode.Place? {
        val separator = value.indexOf(',')
        if (separator <= 0) return null
        val longitude = value.substring(0, separator).trim().toDoubleOrNull() ?: return null
        val latitude = value.substring(separator + 1).trim().toDoubleOrNull() ?: return null
        return RoutingConfig.place(label, longitude, latitude)
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
