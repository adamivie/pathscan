package com.pathscan.app.dash

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pathscan.app.ui.AppStyle
import com.pathscan.app.ui.GaugeGradient
import com.pathscan.app.ui.LocalAppStyle
import com.pathscan.app.ui.Tokens
import com.pathscan.app.ui.numberStyle
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

// ------------------------------------------------------------------------------------- model glue

/** Everything a widget needs, resolved once: metric, display units, current status. */
class GaugeData(
    val spec: WidgetSpec,
    val metric: Metric,
    /** Current value in metric units, or null when nothing has been read yet. */
    val value: Double?,
    val peak: Double?,
    val series: Series,
    val unsupported: Boolean,
    private val imperial: Boolean,
) {
    val label: String get() = spec.label ?: metric.short
    val unit: String get() = metric.unit(imperial)
    fun disp(v: Double): Double = metric.display(v, imperial)
    val minD: Double get() = min(disp(spec.min), disp(spec.max))
    val maxD: Double get() = max(disp(spec.min), disp(spec.max))
    val decimals: Int get() = metric.decimals(minD, maxD)
    val status: Status? get() = value?.let { spec.status(it, metric) }
    fun fraction(v: Double): Float = if (spec.max == spec.min) 0f else ((v - spec.min) / (spec.max - spec.min)).toFloat().coerceIn(0f, 1f)
    fun text(v: Double?): String = when {
        unsupported -> "N/A"
        v == null -> "—"
        else -> fmt(disp(v), decimals)
    }
}

fun fmt(v: Double, decimals: Int): String {
    val s = if (decimals == 0) "%.0f".format(v) else "%.${decimals}f".format(v)
    // Avoid "-0" / "-0.00" for values that round to zero.
    return if (s.startsWith("-") && s.drop(1).all { it == '0' || it == '.' || it == ',' }) s.drop(1) else s
}

fun levelColor(level: Level, accent: Color): Color = when (level) {
    Level.NORMAL -> accent
    Level.WARNING -> Tokens.Warning
    Level.CRITICAL -> Tokens.Critical
}

private fun zoneColor(level: Level): Color = when (level) {
    Level.NORMAL -> Tokens.Good
    Level.WARNING -> Tokens.Warning
    Level.CRITICAL -> Tokens.Critical
}

private fun gradientFor(spec: WidgetSpec, style: AppStyle): List<Color> =
    (GaugeGradient.entries.firstOrNull { it.name == spec.gradient } ?: style.gradient).colors(style.accent)

/** Color at fraction [f] along a three-stop gradient. */
private fun gradientAt(colors: List<Color>, f: Float): Color =
    if (f < 0.5f) lerp(colors[0], colors[1], f * 2) else lerp(colors[1], colors[2], (f - 0.5f) * 2)

@Composable
private fun animatedFraction(target: Float, style: AppStyle): Float {
    val v by animateFloatAsState(
        target,
        if (style.animations) spring(dampingRatio = 0.62f, stiffness = 80f) else snap(),
        label = "needle",
    )
    return v
}

/** Classic "needle sweep" when live data starts: up to full scale and back. */
@Composable
fun rememberSweep(token: Long, style: AppStyle): Float {
    val a = remember { Animatable(0f) }
    LaunchedEffect(token) {
        if (token != 0L && style.needleSweep && style.animations) {
            a.animateTo(1f, tween(650))
            a.animateTo(0f, tween(900))
        }
    }
    return a.value
}

@Composable
private fun criticalPulse(active: Boolean, style: AppStyle): Float {
    if (!active || !style.animations) return 1f
    val t = rememberInfiniteTransition(label = "pulse")
    val v by t.animateFloat(0.45f, 1f, infiniteRepeatable(tween(650), RepeatMode.Reverse), label = "p")
    return v
}

private fun Float.toSpUnit(scope: DrawScope) = with(scope) { this@toSpUnit.toSp() }

private fun DrawScope.textCentered(m: TextMeasurer, text: String, center: Offset, style: TextStyle) {
    val l = m.measure(text, style)
    drawText(l, topLeft = Offset(center.x - l.size.width / 2f, center.y - l.size.height / 2f))
}

/** An arc with layered translucent strokes underneath for a soft glow. */
private fun DrawScope.glowArc(brush: Brush, start: Float, sweep: Float, topLeft: Offset, size: Size, width: Float, glow: Float) {
    if (sweep <= 0.01f) return
    if (glow > 0f) {
        for (i in 3 downTo 1) {
            drawArc(brush, start, sweep, false, topLeft, size, alpha = 0.09f * glow, style = Stroke(width + i * width * 0.85f * glow, cap = StrokeCap.Round))
        }
    }
    drawArc(brush, start, sweep, false, topLeft, size, style = Stroke(width, cap = StrokeCap.Round))
}

private fun polar(c: Offset, r: Float, deg: Float): Offset {
    val rad = deg * PI.toFloat() / 180f
    return Offset(c.x + r * cos(rad), c.y + r * sin(rad))
}

fun niceStep(range: Double, target: Int = 6): Double {
    if (range <= 0) return 1.0
    val raw = range / target
    val mag = 10.0.pow(floor(log10(raw)))
    val n = raw / mag
    return (if (n < 1.5) 1.0 else if (n < 3.0) 2.0 else if (n < 7.0) 5.0 else 10.0) * mag
}

// ------------------------------------------------------------------------------------- status pill

/**
 * A fixed-height slot for a gauge's status pill, so the gauge above does not resize when the
 * status moves between normal (no pill) and warning/critical (pill shown).
 */
@Composable
private fun PillSlot(status: Status?, pulse: Float) {
    Box(Modifier.heightIn(min = 26.dp), contentAlignment = Alignment.Center) {
        if (status != null && status.level != Level.NORMAL) StatusPill(status, pulse)
    }
}

@Composable
fun StatusPill(status: Status, pulse: Float = 1f) {
    val c = zoneColor(status.level).copy(alpha = pulse.coerceIn(0.5f, 1f))
    Row(
        Modifier.background(c, RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (status.level == Level.NORMAL) Icons.Filled.CheckCircle else Icons.Filled.Warning,
            contentDescription = null,
            tint = Tokens.onStatus(zoneColor(status.level)),
            modifier = Modifier.size(12.dp),
        )
        Spacer(Modifier.width(4.dp))
        Text(status.word, color = Tokens.onStatus(zoneColor(status.level)), fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}

// ------------------------------------------------------------------------------------- ring

/** HUD ring: 270° arc with a gradient sweep, glow, threshold ticks and a peak dot. */
@Composable
fun RingGauge(d: GaugeData, sweepToken: Long, modifier: Modifier = Modifier) {
    val style = LocalAppStyle.current
    val m = rememberTextMeasurer()
    val num = numberStyle()
    val sweep = rememberSweep(sweepToken, style)
    val f = max(animatedFraction(d.value?.let(d::fraction) ?: 0f, style), sweep)
    val status = d.status
    val pulse = criticalPulse(status?.level == Level.CRITICAL, style)
    val colors = gradientFor(d.spec, style)
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(Modifier.fillMaxWidth().aspectRatio(1f)) {
            val dim = size.minDimension
            val w = dim * 0.075f
            val inset = w * 1.9f
            val tl = Offset(inset, inset)
            val sz = Size(dim - inset * 2, dim - inset * 2)
            val c = center
            val start = 135f
            val total = 270f
            drawArc(Color.White.copy(alpha = 0.09f), start, total, false, tl, sz, style = Stroke(w, cap = StrokeCap.Round))
            // Threshold zones as a thin outer ring.
            if (d.spec.hasThresholds) {
                val zr = sz.width / 2 + w * 1.05f
                val segs = 90
                for (i in 0 until segs) {
                    val v = d.spec.min + (d.spec.max - d.spec.min) * (i + 0.5) / segs
                    val lvl = d.spec.levelAt(v)
                    if (lvl == Level.NORMAL) continue
                    drawArc(
                        zoneColor(lvl), start + total * i / segs, total / segs + 0.4f, false,
                        Offset(c.x - zr, c.y - zr), Size(zr * 2, zr * 2), style = Stroke(w * 0.28f),
                    )
                }
            }
            val brush = Brush.sweepGradient(
                0f to colors[0], total / 360f * 0.5f to colors[1], total / 360f to colors[2], 1f to colors[0],
                center = c,
            )
            rotate(start, c) {
                glowArc(brush, 0f, total * f, tl, sz, w, style.glow * pulse)
            }
            if (style.showPeak && d.peak != null && d.value != null) {
                val p = polar(c, sz.width / 2, start + total * d.fraction(d.peak))
                drawCircle(Color.White.copy(alpha = 0.85f), w * 0.22f, p)
            }
            val valueStyle = num.copy(
                fontSize = (dim * 0.2f).toSpUnit(this), color = Tokens.TextPrimary,
                shadow = Shadow(style.accent.copy(alpha = 0.8f * style.glow), blurRadius = 24f * style.glow),
            )
            textCentered(m, d.text(d.value), Offset(c.x, c.y - dim * 0.03f), valueStyle)
            textCentered(
                m, listOf(d.unit, d.label).filter { it.isNotBlank() }.joinToString("  "),
                Offset(c.x, c.y + dim * 0.14f),
                TextStyle(fontSize = (dim * 0.065f).toSpUnit(this), color = Tokens.TextSecondary, fontWeight = FontWeight.SemiBold),
            )
        }
        PillSlot(status, pulse)
    }
}

// ------------------------------------------------------------------------------------- dial

/** Car-cluster dial: bezel, zone band, numbered ticks, tapered glowing needle. */
@Composable
fun DialGauge(d: GaugeData, sweepToken: Long, modifier: Modifier = Modifier) {
    val style = LocalAppStyle.current
    val m = rememberTextMeasurer()
    val num = numberStyle()
    val sweep = rememberSweep(sweepToken, style)
    val f = max(animatedFraction(d.value?.let(d::fraction) ?: 0f, style), sweep)
    val status = d.status
    val pulse = criticalPulse(status?.level == Level.CRITICAL, style)
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(Modifier.fillMaxWidth().aspectRatio(1f)) {
            val r = size.minDimension / 2f * 0.98f
            val c = center
            val start = 150f
            val total = 240f
            // Bezel and face.
            drawCircle(Brush.linearGradient(listOf(Color(0xFF5A626D), Color(0xFF15181D), Color(0xFF3A4048)), start = Offset(c.x - r, c.y - r), end = Offset(c.x + r, c.y + r)), r, c)
            drawCircle(Brush.radialGradient(listOf(Color(0xFF1E242C), Color(0xFF07090C)), center = Offset(c.x, c.y - r * 0.3f), radius = r * 1.2f), r * 0.93f, c)
            // Zone band.
            val bandR = r * 0.83f
            val bandW = r * 0.075f
            val segs = 120
            for (i in 0 until segs) {
                val v = d.spec.min + (d.spec.max - d.spec.min) * (i + 0.5) / segs
                val color = if (d.spec.hasThresholds) zoneColor(d.spec.levelAt(v)) else style.accent.copy(alpha = 0.55f)
                drawArc(color, start + total * i / segs, total / segs + 0.5f, false, Offset(c.x - bandR, c.y - bandR), Size(bandR * 2, bandR * 2), style = Stroke(bandW))
            }
            // Ticks and numbers (labels divided by 1000 for big scales, e.g. RPM).
            val minD = d.minD
            val maxD = d.maxD
            val scaleDiv = if (maxD >= 2000) 1000.0 else 1.0
            val step = niceStep((maxD - minD) / scaleDiv, 7) * scaleDiv
            val minor = step / 5
            var t = ceil(minD / minor) * minor
            val labelStyle = num.copy(fontSize = (r * 0.13f).toSpUnit(this), color = Tokens.TextPrimary.copy(alpha = 0.9f), fontWeight = FontWeight.SemiBold)
            while (t <= maxD + minor * 0.01) {
                val frac = ((t - minD) / (maxD - minD)).toFloat()
                val ang = start + total * frac
                val major = abs((t / step) - Math.round(t / step)) < 1e-6
                val outer = r * 0.77f
                val inner = if (major) r * 0.66f else r * 0.72f
                drawLine(Color.White.copy(alpha = if (major) 0.92f else 0.4f), polar(c, inner, ang), polar(c, outer, ang), strokeWidth = if (major) r * 0.022f else r * 0.01f, cap = StrokeCap.Round)
                if (major) textCentered(m, fmt(t / scaleDiv, if (step / scaleDiv < 1) 1 else 0), polar(c, r * 0.53f, ang), labelStyle)
                t += minor
            }
            // Peak marker.
            if (style.showPeak && d.peak != null && d.value != null) {
                val pa = start + total * d.fraction(d.peak)
                val tip = polar(c, r * 0.775f, pa)
                val path = Path().apply {
                    moveTo(tip.x, tip.y)
                    val a = polar(c, r * 0.86f, pa - 2.6f)
                    val b = polar(c, r * 0.86f, pa + 2.6f)
                    lineTo(a.x, a.y); lineTo(b.x, b.y); close()
                }
                drawPath(path, Color.White.copy(alpha = 0.85f))
            }
            // Needle.
            val na = start + total * f
            val needleColor = status?.let { levelColor(it.level, style.accent) } ?: style.accent
            val tip = polar(c, r * 0.8f, na)
            val tail = polar(c, r * 0.16f, na + 180f)
            val l = polar(c, r * 0.035f, na + 90f)
            val rr = polar(c, r * 0.035f, na - 90f)
            val needle = Path().apply { moveTo(tip.x, tip.y); lineTo(l.x, l.y); lineTo(tail.x, tail.y); lineTo(rr.x, rr.y); close() }
            if (style.glow > 0f) {
                for (i in 3 downTo 1) drawPath(needle, needleColor.copy(alpha = 0.12f * style.glow * pulse), style = Stroke(r * 0.02f * i * style.glow + 1f, cap = StrokeCap.Round))
            }
            drawPath(needle, Brush.linearGradient(listOf(needleColor, lerp(needleColor, Color.White, 0.35f)), start = tail, end = tip))
            drawCircle(Color(0xFF0B0D11), r * 0.075f, c)
            drawCircle(needleColor, r * 0.075f, c, style = Stroke(r * 0.022f))
            // Readout in the open bottom of the dial.
            val valueStyle = num.copy(
                fontSize = (r * 0.3f).toSpUnit(this), color = Tokens.TextPrimary,
                shadow = Shadow(needleColor.copy(alpha = 0.7f * style.glow), blurRadius = 20f * style.glow),
            )
            textCentered(m, d.text(d.value), Offset(c.x, c.y + r * 0.42f), valueStyle)
            val sub = buildString {
                append(d.label)
                if (d.unit.isNotBlank() && !d.unit.equals(d.label, ignoreCase = true)) append("  ").append(d.unit)
                if (scaleDiv > 1) append("  ×1000")
            }
            textCentered(m, sub, Offset(c.x, c.y + r * 0.66f), TextStyle(fontSize = (r * 0.1f).toSpUnit(this), color = Tokens.TextSecondary, fontWeight = FontWeight.SemiBold))
        }
        PillSlot(status, pulse)
    }
}

// ------------------------------------------------------------------------------------- header row

@Composable
private fun HeaderRow(d: GaugeData, big: Boolean = false) {
    val status = d.status
    val style = LocalAppStyle.current
    val pulse = criticalPulse(status?.level == Level.CRITICAL, style)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(d.label, style = MaterialTheme.typography.labelLarge, color = Tokens.TextSecondary, modifier = Modifier.weight(1f))
        if (status != null && status.level != Level.NORMAL) {
            StatusPill(status, pulse)
            Spacer(Modifier.width(8.dp))
        }
        Text(
            d.text(d.value),
            style = numberStyle().copy(
                fontSize = if (big) 30.sp else 20.sp, color = Tokens.TextPrimary,
                shadow = Shadow(style.accent.copy(alpha = 0.7f * style.glow), blurRadius = 18f * style.glow),
            ),
        )
        if (d.unit.isNotBlank()) Text(" ${d.unit}", style = MaterialTheme.typography.labelMedium, color = Tokens.TextSecondary)
    }
}

// ------------------------------------------------------------------------------------- bar

/** Horizontal bar with gradient fill; bipolar ranges (e.g. fuel trims) fill from zero. */
@Composable
fun BarGauge(d: GaugeData, sweepToken: Long, modifier: Modifier = Modifier) {
    val style = LocalAppStyle.current
    val sweep = rememberSweep(sweepToken, style)
    val target = d.value?.let(d::fraction) ?: d.fraction(0.0.coerceIn(d.spec.min, d.spec.max))
    val f = max(animatedFraction(target, style), sweep)
    val colors = gradientFor(d.spec, style)
    val zero = if (d.spec.min < 0 && d.spec.max > 0) d.fraction(0.0) else 0f
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HeaderRow(d)
        Canvas(Modifier.fillMaxWidth().height(14.dp)) {
            val h = size.height
            val cr = CornerRadius(h / 2, h / 2)
            drawRoundRect(Color.White.copy(alpha = 0.08f), cornerRadius = cr)
            val a = min(zero, f) * size.width
            val b = max(zero, f) * size.width
            val brush = Brush.horizontalGradient(colors, startX = 0f, endX = size.width)
            if (style.glow > 0f) {
                drawRoundRect(brush, Offset(a, -h * 0.35f), Size(b - a, h * 1.7f), CornerRadius(h, h), alpha = 0.18f * style.glow)
            }
            clipRect(a, 0f, b, h) { drawRoundRect(brush, cornerRadius = cr) }
            if (zero > 0f) drawLine(Tokens.TextSecondary, Offset(zero * size.width, -2f), Offset(zero * size.width, h + 2f), strokeWidth = 2f)
            // Threshold marks.
            listOfNotNull(
                d.spec.warnHigh?.let { it to Level.WARNING }, d.spec.critHigh?.let { it to Level.CRITICAL },
                d.spec.warnLow?.let { it to Level.WARNING }, d.spec.critLow?.let { it to Level.CRITICAL },
            ).forEach { (v, lvl) ->
                val x = d.fraction(v) * size.width
                drawLine(zoneColor(lvl), Offset(x, -3f), Offset(x, h + 3f), strokeWidth = 3f, cap = StrokeCap.Round)
            }
        }
        ScaleLabels(d)
    }
}

@Composable
private fun ScaleLabels(d: GaugeData) {
    Row(Modifier.fillMaxWidth()) {
        Text(fmt(d.minD, d.decimals), style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted, modifier = Modifier.weight(1f))
        Text(fmt(d.maxD, d.decimals), style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted)
    }
}

// ------------------------------------------------------------------------------------- LED bar

/** Segmented LED meter; lit segments glow in their zone color (or the gradient without zones). */
@Composable
fun LedGauge(d: GaugeData, sweepToken: Long, modifier: Modifier = Modifier) {
    val style = LocalAppStyle.current
    val sweep = rememberSweep(sweepToken, style)
    val f = max(animatedFraction(d.value?.let(d::fraction) ?: 0f, style), sweep)
    val colors = gradientFor(d.spec, style)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HeaderRow(d)
        Canvas(Modifier.fillMaxWidth().height(20.dp)) {
            val n = 24
            val gap = 3.dp.toPx()
            val w = (size.width - gap * (n - 1)) / n
            for (i in 0 until n) {
                val segF = (i + 0.5f) / n
                val lit = segF <= f
                val v = d.spec.min + (d.spec.max - d.spec.min) * segF
                val color = if (d.spec.hasThresholds) zoneColor(d.spec.levelAt(v)) else gradientAt(colors, segF)
                val x = i * (w + gap)
                if (lit && style.glow > 0f) {
                    drawRoundRect(color.copy(alpha = 0.25f * style.glow), Offset(x - 2f, -3f), Size(w + 4f, size.height + 6f), CornerRadius(5f, 5f))
                }
                drawRoundRect(
                    if (lit) color else Color.White.copy(alpha = 0.06f),
                    Offset(x, 0f), Size(w, size.height), CornerRadius(3.dp.toPx(), 3.dp.toPx()),
                )
            }
        }
        ScaleLabels(d)
    }
}

// ------------------------------------------------------------------------------------- digital

/** Big glowing number with a trend line of the last minute. */
@Composable
fun DigitalGauge(d: GaugeData, wide: Boolean, modifier: Modifier = Modifier) {
    val style = LocalAppStyle.current
    val status = d.status
    val pulse = criticalPulse(status?.level == Level.CRITICAL, style)
    val tint = status?.let { levelColor(it.level, style.accent) } ?: style.accent
    val recent = d.series.window(60_000)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(d.label, style = MaterialTheme.typography.labelLarge, color = Tokens.TextSecondary, modifier = Modifier.weight(1f))
            if (status != null && status.level != Level.NORMAL) StatusPill(status, pulse)
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                d.text(d.value),
                style = numberStyle().copy(
                    fontSize = if (wide) 56.sp else 42.sp, color = Tokens.TextPrimary,
                    shadow = Shadow(tint.copy(alpha = 0.85f * style.glow), blurRadius = 30f * style.glow),
                ),
            )
            if (d.unit.isNotBlank()) {
                Text(" ${d.unit}", style = MaterialTheme.typography.titleMedium, color = Tokens.TextSecondary, modifier = Modifier.padding(bottom = 8.dp))
            }
        }
        Sparkline(recent, d, tint, Modifier.fillMaxWidth().height(36.dp))
        if (recent.size > 1) {
            val lo = recent.values.min().toDouble()
            val hi = recent.values.max().toDouble()
            Text(
                "min ${fmt(d.disp(lo), d.decimals)}  ·  max ${fmt(d.disp(hi), d.decimals)}",
                style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted,
            )
        }
    }
}

@Composable
private fun Sparkline(s: Series, d: GaugeData, color: Color, modifier: Modifier) {
    val style = LocalAppStyle.current
    Canvas(modifier) {
        if (s.size < 2) {
            drawLine(Tokens.Grid, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), strokeWidth = 1f)
            return@Canvas
        }
        val lo = s.values.min()
        val hi = s.values.max()
        val span = if (hi - lo < 1e-6f) 1f else hi - lo
        val t0 = s.times.first()
        val t1 = s.times.last()
        val tSpan = max(1L, t1 - t0).toFloat()
        val line = Path()
        for (i in 0 until s.size) {
            val x = (s.times[i] - t0) / tSpan * size.width
            val y = size.height - (s.values[i] - lo) / span * size.height * 0.9f - size.height * 0.05f
            if (i == 0) line.moveTo(x, y) else line.lineTo(x, y)
        }
        val area = Path().apply { addPath(line); lineTo(size.width, size.height); lineTo(0f, size.height); close() }
        drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = 0.32f), Color.Transparent)))
        if (style.glow > 0f) drawPath(line, color.copy(alpha = 0.2f * style.glow), style = Stroke(6.dp.toPx(), cap = StrokeCap.Round))
        drawPath(line, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
    }
}

// ------------------------------------------------------------------------------------- chart

/**
 * Area chart over a time window with recessive grid, dashed threshold lines and a touch scrub:
 * press and drag to read the exact value and age of any sample.
 */
@Composable
fun ChartGauge(d: GaugeData, wide: Boolean, modifier: Modifier = Modifier) {
    val style = LocalAppStyle.current
    val m = rememberTextMeasurer()
    val windowMs = d.spec.windowSec * 1000L
    val s = d.series.window(windowMs)
    var touch by remember { mutableStateOf<Offset?>(null) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HeaderRow(d, big = wide)
        Box {
            Canvas(
                Modifier.fillMaxWidth().height(if (wide) 170.dp else 120.dp).pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        touch = down.position
                        down.consume()
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull() ?: break
                            if (!ch.pressed) break
                            touch = ch.position
                            ch.consume()
                        }
                        touch = null
                    }
                },
            ) {
                val labelW = 34.dp.toPx()
                val bottomH = 16.dp.toPx()
                val plotW = size.width - labelW
                val plotH = size.height - bottomH
                // Y range: the widget range, widened if data goes past it.
                var lo = d.minD
                var hi = d.maxD
                for (v in s.values) {
                    val dv = d.disp(v.toDouble())
                    if (dv < lo) lo = dv
                    if (dv > hi) hi = dv
                }
                if (hi - lo < 1e-9) hi = lo + 1
                fun y(v: Double) = (plotH - (v - lo) / (hi - lo) * plotH).toFloat()
                val small = TextStyle(fontSize = 10.sp, color = Tokens.TextMuted)
                // Grid.
                val step = niceStep(hi - lo, 4)
                var g = ceil(lo / step) * step
                while (g <= hi + step * 1e-6) {
                    val yy = y(g)
                    drawLine(Tokens.Grid, Offset(labelW, yy), Offset(size.width, yy), strokeWidth = 1f)
                    val l = m.measure(fmt(g, if (step < 1) d.decimals else 0), small)
                    drawText(l, topLeft = Offset(labelW - l.size.width - 6f, yy - l.size.height / 2f))
                    g += step
                }
                // Thresholds.
                listOfNotNull(
                    d.spec.warnHigh?.let { it to Level.WARNING }, d.spec.critHigh?.let { it to Level.CRITICAL },
                    d.spec.warnLow?.let { it to Level.WARNING }, d.spec.critLow?.let { it to Level.CRITICAL },
                ).forEach { (v, lvl) ->
                    val yy = y(d.disp(v))
                    drawLine(zoneColor(lvl).copy(alpha = 0.8f), Offset(labelW, yy), Offset(size.width, yy), strokeWidth = 1.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)))
                }
                // Time axis labels.
                val tl = m.measure("-${d.spec.windowSec}s", small)
                drawText(tl, topLeft = Offset(labelW, plotH + 2f))
                val nl = m.measure("now", small)
                drawText(nl, topLeft = Offset(size.width - nl.size.width, plotH + 2f))
                if (s.size < 2) return@Canvas
                val tEnd = s.times.last()
                val tStart = tEnd - windowMs
                fun x(t: Long) = labelW + (t - tStart).toFloat() / windowMs * plotW
                val line = Path()
                for (i in 0 until s.size) {
                    val px = x(s.times[i])
                    val py = y(d.disp(s.values[i].toDouble()))
                    if (i == 0) line.moveTo(px, py) else line.lineTo(px, py)
                }
                val accent = style.accent
                val area = Path().apply {
                    addPath(line)
                    lineTo(x(s.times.last()), plotH); lineTo(x(s.times.first()), plotH); close()
                }
                drawPath(area, Brush.verticalGradient(listOf(accent.copy(alpha = 0.35f), Color.Transparent), startY = 0f, endY = plotH))
                if (style.glow > 0f) drawPath(line, accent.copy(alpha = 0.22f * style.glow), style = Stroke(7.dp.toPx(), cap = StrokeCap.Round))
                drawPath(line, accent, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                // Scrub.
                val t = touch
                if (t != null) {
                    var best = 0
                    var bestDx = Float.MAX_VALUE
                    for (i in 0 until s.size) {
                        val dx = abs(x(s.times[i]) - t.x)
                        if (dx < bestDx) { bestDx = dx; best = i }
                    }
                    val px = x(s.times[best])
                    val v = d.disp(s.values[best].toDouble())
                    val py = y(v)
                    drawLine(Tokens.Axis, Offset(px, 0f), Offset(px, plotH), strokeWidth = 1.5f)
                    drawCircle(Color(0xFF0B0D11), 7.dp.toPx(), Offset(px, py))
                    drawCircle(accent, 5.dp.toPx(), Offset(px, py))
                    val ageS = (tEnd - s.times[best]) / 1000.0
                    val l1 = m.measure("${fmt(v, d.decimals)} ${d.unit}".trim(), TextStyle(fontSize = 13.sp, color = Tokens.TextPrimary, fontWeight = FontWeight.Bold))
                    val l2 = m.measure(if (ageS < 0.05) "now" else "-${"%.1f".format(ageS)} s", TextStyle(fontSize = 11.sp, color = Tokens.TextSecondary))
                    val bw = max(l1.size.width, l2.size.width) + 20f
                    val bh = l1.size.height + l2.size.height + 14f
                    val bx = (if (px + bw + 12f > size.width) px - bw - 12f else px + 12f).coerceAtLeast(labelW)
                    val by = (py - bh - 10f).coerceAtLeast(0f)
                    drawRoundRect(Color(0xF0161A20), Offset(bx, by), Size(bw, bh), CornerRadius(10f, 10f))
                    drawRoundRect(Color.White.copy(alpha = 0.14f), Offset(bx, by), Size(bw, bh), CornerRadius(10f, 10f), style = Stroke(1f))
                    drawText(l1, topLeft = Offset(bx + 10f, by + 6f))
                    drawText(l2, topLeft = Offset(bx + 10f, by + 8f + l1.size.height))
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------- lamp

/** Warning lamp: dark when fine, glowing in its status color (pulsing when critical) otherwise. */
@Composable
fun LampGauge(d: GaugeData, modifier: Modifier = Modifier) {
    val style = LocalAppStyle.current
    val status = d.status
    val active = status != null && status.level != Level.NORMAL
    val pulse = criticalPulse(active && (status?.level == Level.CRITICAL || d.metric.isLamp), style)
    val color = when {
        status == null -> Tokens.TextMuted
        d.metric.isLamp && active -> Tokens.Warning
        else -> zoneColor(status.level)
    }
    val detail = when {
        d.unsupported -> "Not reported"
        status == null -> "Waiting for data"
        d.metric.isLamp -> if (active) "On" else "Off"
        else -> "${d.text(d.value)} ${d.unit}".trim()
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(30.dp)) {
                val r = size.minDimension / 2
                if (active) {
                    drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.55f * pulse * (0.4f + style.glow)), Color.Transparent), radius = r), r)
                    drawCircle(Brush.radialGradient(listOf(lerp(color, Color.White, 0.45f), color), radius = r * 0.45f), r * 0.42f)
                } else {
                    drawCircle(Color.White.copy(alpha = 0.06f), r * 0.42f)
                    drawCircle(color.copy(alpha = if (status == null) 0.3f else 0.55f), r * 0.42f, style = Stroke(2f))
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(
                d.label, style = MaterialTheme.typography.labelLarge, color = Tokens.TextPrimary,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                detail, style = MaterialTheme.typography.bodySmall, color = Tokens.TextSecondary,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            if (status != null) StatusPill(status, pulse)
        }
    }
}

// ------------------------------------------------------------------------------------- dispatcher

@Composable
fun DashWidget(spec: WidgetSpec, live: LiveState, modifier: Modifier = Modifier) {
    val style = LocalAppStyle.current
    val metric = Metrics.get(spec.key)
    if (metric == null) {
        Text("Unknown value", color = Tokens.TextSecondary, modifier = modifier)
        return
    }
    val d = GaugeData(
        spec = spec,
        metric = metric,
        value = live.values[spec.key],
        peak = live.peaks[spec.key],
        series = live.series[spec.key] ?: Series.EMPTY,
        unsupported = spec.key in live.unsupported,
        imperial = style.imperial,
    )
    when (spec.type) {
        WidgetType.DIAL -> DialGauge(d, live.sweepToken, modifier)
        WidgetType.RING -> RingGauge(d, live.sweepToken, modifier)
        WidgetType.BAR -> BarGauge(d, live.sweepToken, modifier)
        WidgetType.LED -> LedGauge(d, live.sweepToken, modifier)
        WidgetType.DIGITAL -> DigitalGauge(d, spec.wide, modifier)
        WidgetType.CHART -> ChartGauge(d, spec.wide, modifier)
        WidgetType.LAMP -> LampGauge(d, modifier)
    }
    if (d.unsupported && spec.type != WidgetType.LAMP) {
        Text("Not reported by this vehicle", style = MaterialTheme.typography.labelSmall, color = Tokens.TextMuted)
    }
}
