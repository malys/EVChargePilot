package com.evsuite.chargepilot

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.evsuite.hardware.telemetry.MonthlyHealth
import com.evsuite.hardware.telemetry.SohEnergySource
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

/**
 * State of health month by month: a dot on its margin of error, oldest on the left. The scale is
 * cut to the figures, because the points of a year of wear vanish on 0–100 %; so these are dots and
 * not columns, whose height would lie on a cut scale. A month nothing measured stays empty and
 * breaks the line.
 */
class HealthTrendView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    /** [percent] is null for a month between two others that measured nothing. */
    data class Point(val month: YearMonth, val percent: Double?, val band: Double)

    data class Axis(val low: Int, val high: Int, val step: Int)

    private val density = resources.displayMetrics.density
    private val accent = ContextCompat.getColor(context, R.color.ev_accent)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.ev_outline)
        strokeWidth = density
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.ev_text_secondary)
        textSize = resources.getDimension(R.dimen.text_label)
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.ev_text_primary)
        textSize = resources.getDimension(R.dimen.text_label)
        textAlign = Paint.Align.CENTER
    }
    /** The card's colour around each value, or a grid line behind it strikes it through. */
    private val haloPaint = Paint(valuePaint).apply {
        color = ContextCompat.getColor(context, R.color.ev_surface)
        style = Paint.Style.STROKE
        strokeWidth = HALO_DP * density
    }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        strokeWidth = LINE_DP * density
    }
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        alpha = BarGaugeView.LIGHT
    }
    private var points: List<Point> = emptyList()

    fun show(points: List<Point>) {
        if (this.points == points) return
        this.points = points
        // Every figure in words: a screen reader has no dots to look at.
        contentDescription = points.filter { it.percent != null }
            .joinToString { "${monthName(it.month)} ${it.month.year}: ${format(it.percent)} %" }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val axis = axis(points) ?: return
        val gap = GAP_DP * density
        val line = labelPaint.textSize
        val left = paddingLeft + labelPaint.measureText("100 %") + gap
        val right = (width - paddingRight).toFloat()
        val top = paddingTop + line * 1.5f
        // Two lines under the axis: the month, and the year where it starts.
        val bottom = height - paddingBottom - line * 2.4f - gap
        if (right <= left || bottom <= top) return
        fun y(percent: Double) = bottom - (bottom - top) * ((percent - axis.low) / (axis.high - axis.low)).toFloat()

        labelPaint.textAlign = Paint.Align.RIGHT
        for (at in axis.low..axis.high step axis.step) {
            canvas.drawLine(left, y(at.toDouble()), right, y(at.toDouble()), gridPaint)
            canvas.drawText("$at %", left - gap, y(at.toDouble()) + line / 3f, labelPaint)
        }

        val slot = (right - left) / points.size
        fun x(index: Int) = left + slot * (index + 0.5f)
        labelPaint.textAlign = Paint.Align.CENTER
        points.forEachIndexed { index, point ->
            canvas.drawText(monthName(point.month), x(index), bottom + gap + line, labelPaint)
            if (index == 0 || point.month.monthValue == 1) {
                canvas.drawText("${point.month.year}", x(index), bottom + gap + line * 2.2f, labelPaint)
            }
            val percent = point.percent ?: return@forEachIndexed
            val half = BAND_DP * density / 2f
            canvas.drawRoundRect(
                x(index) - half, y(percent + point.band), x(index) + half, y(percent - point.band),
                half, half, bandPaint,
            )
            points.getOrNull(index + 1)?.percent?.let { next ->
                canvas.drawLine(x(index), y(percent), x(index + 1), y(next), markPaint)
            }
        }
        points.forEachIndexed { index, point ->
            val percent = point.percent ?: return@forEachIndexed
            canvas.drawCircle(x(index), y(percent), DOT_DP * density, markPaint)
            canvas.drawText(format(percent), x(index), y(percent + point.band) - gap, haloPaint)
            canvas.drawText(format(percent), x(index), y(percent + point.band) - gap, valuePaint)
        }
    }

    private fun monthName(month: YearMonth) =
        month.format(DateTimeFormatter.ofPattern("LLL", Locale.getDefault()))

    private fun format(percent: Double?) = String.format(Locale.getDefault(), "%.1f", percent)

    companion object {
        const val MAX_MONTHS = 24
        private const val GAP_DP = 8f
        private const val LINE_DP = 2f
        private const val DOT_DP = 6f
        private const val BAND_DP = 16f
        private const val HALO_DP = 6f

        /**
         * The last [MAX_MONTHS] months of [source], and of it alone: two sources measure at two
         * places, and a line from one to the other would draw a wear that never happened.
         */
        fun points(months: List<MonthlyHealth>, source: SohEnergySource, whenNewKwh: Double): List<Point> {
            val measured = months.filter { it.source == source }.associateBy { it.month }
            val last = measured.keys.maxOrNull() ?: return emptyList()
            val first = maxOf(measured.keys.min(), last.minusMonths(MAX_MONTHS - 1L))
            return generateSequence(first) { it.plusMonths(1) }.takeWhile { it <= last }.map { month ->
                val value = measured[month]
                Point(
                    month,
                    value?.let { it.usableCapacityKwh * 100.0 / whenNewKwh },
                    (value?.bandKwh ?: 0.0) * 100.0 / whenNewKwh,
                )
            }.toList()
        }

        /** Whole steps around every margin, never under two of them. Null with nothing to show. */
        fun axis(points: List<Point>): Axis? {
            val known = points.filter { it.percent != null }
            if (known.isEmpty()) return null
            val min = known.minOf { it.percent!! - it.band }
            val max = known.maxOf { it.percent!! + it.band }
            val step = if (max - min <= 30.0) 5 else 20
            val low = (floor(min / step) * step).toInt().coerceAtLeast(0)
            return Axis(low, maxOf((ceil(max / step) * step).toInt(), low + 2 * step), step)
        }
    }
}
