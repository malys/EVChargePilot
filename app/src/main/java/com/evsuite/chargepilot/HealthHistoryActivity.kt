package com.evsuite.chargepilot

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.evsuite.chargepilot.databinding.ActivityHealthHistoryBinding
import com.evsuite.hardware.telemetry.SohEnergySource
import com.evsuite.hardware.telemetry.StateOfHealthEstimate
import com.evsuite.hardware.telemetry.StateOfHealthEstimator
import com.evsuite.hardware.telemetry.StateOfHealthResult
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The battery page's state of health, month by month: the same source as the figure that was
 * tapped, so the last dot and that figure can never come from two places.
 */
class HealthHistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHealthHistoryBinding
    private val disk = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "chargepilot-health-history")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHealthHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.backAction.setOnClickListener { finish() }
        disk.execute {
            val whenNewKwh = VehicleSettings.read(this).usableCapacityKwhWhenNew
            val learned = LocalBatteryLearning.refresh(filesDir, whenNewKwh)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) render(learned, whenNewKwh)
            }
        }
    }

    override fun onDestroy() {
        disk.shutdownNow()
        super.onDestroy()
    }

    private fun render(learned: BatteryLearningSnapshot, whenNewKwh: Double) {
        val estimate = when (val health = learned.health) {
            is StateOfHealthResult.Ready -> health.estimate
            is StateOfHealthResult.Provisional -> health.estimate
            is StateOfHealthResult.Unavailable -> null
        }
        // A ledger that measures nothing any more still has the months it measured before.
        val source = estimate?.source ?: learned.months.lastOrNull()?.source
        val points = source?.let { HealthTrendView.points(learned.months, it, whenNewKwh) }.orEmpty()
        binding.healthTrendChart.show(points)
        if (source == null || points.isEmpty()) {
            binding.healthTrendChart.visibility = View.GONE
            binding.healthLegend.text =
                getString(R.string.health_history_empty, StateOfHealthEstimator.MIN_SOC_DROP_PERCENT)
            return
        }
        val first = points.first().month
        binding.healthLegend.text = getString(
            R.string.health_history_legend,
            getString(source.label),
            learned.months.filter { it.source == source && it.month >= first }.sumOf { it.windowCount },
        )
        binding.healthTrendText.text = trendText(estimate)
    }

    private fun trendText(estimate: StateOfHealthEstimate?): String {
        val trend = estimate?.trendPercentPoints
            ?: return getString(R.string.battery_health_trend_unavailable)
        return getString(
            R.string.battery_health_trend,
            String.format(Locale.getDefault(), "%+.1f pt", trend),
            estimate.spanDays,
        )
    }
}

internal val SohEnergySource.label: Int
    get() = when (this) {
        SohEnergySource.VEHICLE_COUNTERS -> R.string.battery_health_source_counters
        SohEnergySource.PACK_PAIR_INTEGRAL -> R.string.battery_health_source_pack_pair
        SohEnergySource.OBSERVED_PAIR -> R.string.battery_health_source_observed_pair
    }
