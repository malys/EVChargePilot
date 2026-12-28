package com.evsuite.chargepilot

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import com.evsuite.chargepilot.databinding.ActivityFavoritesBinding
import com.evsuite.chargepilot.route.DestinationFavorites
import com.evsuite.chargepilot.route.LocationSource
import com.evsuite.chargepilot.route.OrsGeocode
import com.evsuite.chargepilot.route.RoutingConfig
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * The saved destinations, managed (owner request 2026-11-29): rename, the driver's own order,
 * remove with a confirmation, the one that is home, and the car's current position saved under a typed name.
 *
 * Choosing a destination stays on [DestinationActivity]; this screen only edits the list, which
 * still travels on the USB stick inside [SettingsTransfer]'s one file.
 */
class FavoritesActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFavoritesBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFavoritesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.backAction.setOnClickListener { finish() }
        binding.favoritesAddHere.setOnClickListener { addHere() }
        render()
    }

    private fun render() {
        val saved = DestinationFavorites.all(this)
        val home = DestinationFavorites.home(this)?.label
        binding.favoritesList.removeAllViews()
        saved.forEachIndexed { index, place ->
            binding.favoritesList.addView(row(binding.favoritesList, place, index, saved.size, place.label == home))
        }
        if (saved.isEmpty()) announce(getString(R.string.charge_stop_favorites_empty))
    }

    private fun row(parent: ViewGroup, place: OrsGeocode.Place, index: Int, count: Int, home: Boolean) =
        layoutInflater.inflate(R.layout.row_favorite, parent, false).apply {
            findViewById<MaterialButton>(R.id.favoriteRename).apply {
                text = if (home) getString(R.string.favorites_home_named, place.label) else place.label
                contentDescription = getString(R.string.favorites_rename_named, place.label)
                setOnClickListener { rename(place) }
            }
            findViewById<MaterialButton>(R.id.favoriteHome).apply {
                contentDescription = getString(
                    if (home) R.string.favorites_home_clear else R.string.favorites_home_set, place.label,
                )
                setOnClickListener {
                    DestinationFavorites.setHome(this@FavoritesActivity, if (home) null else place.label)
                    announce(getString(if (home) R.string.favorites_home_cleared else R.string.favorites_home_saved))
                    render()
                }
            }
            findViewById<MaterialButton>(R.id.favoriteUp).apply {
                isEnabled = index > 0
                setOnClickListener { move(place, -1) }
            }
            findViewById<MaterialButton>(R.id.favoriteDown).apply {
                isEnabled = index < count - 1
                setOnClickListener { move(place, +1) }
            }
            findViewById<MaterialButton>(R.id.favoriteRemove).setOnClickListener { remove(place) }
        }

    private fun move(place: OrsGeocode.Place, delta: Int) {
        DestinationFavorites.move(this, place.label, delta)
        render()
    }

    private fun rename(place: OrsGeocode.Place) {
        val input = EditText(this).apply {
            setSingleLine()
            setText(place.label)
            setSelection(text.length)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.favorites_rename)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val to = input.text.toString()
                announce(
                    if (DestinationFavorites.rename(this, place.label, to)) getString(R.string.favorites_renamed)
                    else getString(R.string.favorites_rename_refused),
                )
                render()
            }
            .show()
    }

    /** Asked first: one tap on a panel must not lose a place the driver typed in once. */
    private fun remove(place: OrsGeocode.Place) {
        MaterialAlertDialogBuilder(this)
            .setMessage(getString(R.string.favorites_remove_confirm, place.label))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.favorites_remove) { _, _ ->
                DestinationFavorites.remove(this, place.label)
                announce(getString(R.string.charge_stop_favorites_removed))
                render()
            }
            .show()
    }

    /** The car's last known position under the typed name; never a request for a new fix. */
    private fun addHere() {
        val label = binding.favoritesHereLabel.text?.toString()?.trim().orEmpty()
        if (label.isEmpty()) return announce(getString(R.string.favorites_here_name_missing))
        val fix = LocationSource.lastKnown(this) ?: return announce(getString(R.string.favorites_here_no_fix))
        val place = RoutingConfig.place(label, fix.longitude, fix.latitude)
            ?: return announce(getString(R.string.favorites_here_no_fix))
        if (DestinationFavorites.isSaved(this, label)) return announce(getString(R.string.favorites_rename_refused))
        if (!DestinationFavorites.save(this, place)) {
            return announce(getString(R.string.charge_stop_favorites_save_failed, DestinationFavorites.MAX_FAVORITES))
        }
        binding.favoritesHereLabel.text?.clear()
        announce(getString(R.string.charge_stop_favorites_saved))
        render()
    }

    private fun announce(text: String) {
        binding.favoritesStatus.text = text
    }

    companion object {
        fun intent(context: Context): Intent = Intent(context, FavoritesActivity::class.java)
    }
}
