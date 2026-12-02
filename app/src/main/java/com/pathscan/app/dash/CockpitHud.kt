package com.pathscan.app.dash

import androidx.compose.animation.core.LinearEasing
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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pathscan.app.ScannerController
import com.pathscan.app.ui.LocalAppStyle
import com.pathscan.app.ui.Tokens
import com.pathscan.app.ui.numberStyle
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** The values the cockpit shows, in fixed positions. */
private object Cockpit {
    const val SPEED = 0x0D
    const val RPM = 0x0C
    const val COOLANT = 0x05
    val readouts = listOf(0x04, 0x11, Metrics.ADAPTER_VOLTAGE, 0x0F)
    val keys: Set<Int> = setOf(SPEED, RPM, COOLANT, Metrics.MIL) + readouts
}

/**
 * Full-screen glass-cockpit HUD in the accent color: speed tape on the left, coolant tape on the
 * right, RPM arc around a digital speed readout, a perspective grid floor that scrolls with
 * speed, scanlines and corner brackets. "Mirror" flips the image so the phone can lie on the
 * dashboard and be read as a reflection in the windshield.
 */
@Composable
fun CockpitHud(controller: ScannerController, canStart: Boolean, onClose: () -> Unit) {
    val live by controller.live.collectAsStateWithLifecycle()
    var mirrored by rememberSaveable { mutableStateOf(false) }
    // Poll exactly what the cockpit shows while it is open; give the page its keys back after.
    DisposableEffect(Unit) {
        val previous = controller.liveKeys.value
        controller.liveKeys.value = Cockpit.keys
        onDispose { controller.liveKeys.value = previous }
    }
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HudCanvas(live, Modifier.fillMaxSize().graphicsLayer { scaleX = if (mirrored) -1f else 1f })
            Row(
                Modifier.fillMaxWidth().safeDrawingPadding().padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = onClose) { Icon(Icons.Filled.Close, contentDescription = "Close cockpit", tint = Tokens.TextSecondary) }
                Box(Modifier.weight(1f))
                TextButton(onClick = { mirrored = !mirrored }) {
                    Text(if (mirrored) "Mirror: on" else "Mirror: off", color = Tokens.TextSecondary)
                }
                IconButton(onClick = { controller.resetPeaks() }) { Icon(Icons.Filled.Refresh, contentDescription = "Reset peaks", tint = Tokens.TextSecondary) }
                if (!live.running) {
                    GlowButton("Start", enabled = canStart, onClick = { controller.startLive() })
                }
            }
        }
    }
}

@Composable
internal fun HudCanvas(live: LiveState, modifier: Modifier) {
    val style = LocalAppStyle.current
    val accent = style.accent
    val glow = style.glow
    val imperial = style.imperial
    val m = rememberTextMeasurer()
    val num = numberStyle()
    val speedMetric = Metrics.get(Cockpit.SPEED)!!
    val rpmMetric = Metrics.get(Cockpit.RPM)!!
    val coolMetric = Metrics.get(Cockpit.COOLANT)!!
    val rpmSpec = WidgetSpec.forMetric(rpmMetric, WidgetType.RING)
    val coolSpec = WidgetSpec.forMetric(coolMetric, WidgetType.RING)

    val animSpec = if (style.animations) spring<Float>(dampingRatio = 0.7f, stiffness = 60f) else snap()
    val speed by animateFloatAsState((live.values[Cockpit.SPEED] ?: 0.0).toFloat(), animSpec, label = "spd")
    val rpm by animateFloatAsState((live.values[Cockpit.RPM] ?: 0.0).toFloat(), animSpec, label = "rpm")
    val coolant by animateFloatAsState((live.values[Cockpit.COOLANT] ?: coolSpec.min).toFloat(), animSpec, label = "ect")
    val sweep = rememberSweep(live.sweepToken, style)

    val clock = remember { mutableStateOf(LocalTime.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            clock.value = LocalTime.now()
            kotlinx.coroutines.delay(1000)
        }
    }
    val time = if (style.animations) {
        val t = rememberInfiniteTransition(label = "hud")
        val v by t.animateFloat(0f, 10_000f, infiniteRepeatable(tween(10_000_000, easing = LinearEasing), RepeatMode.Restart), label = "t")
        v
    } else {
        0f
    }

    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val u = min(w, h)
        // Atmosphere.
        drawRect(Brush.verticalGradient(listOf(Color(0xFF020408), Color(0xFF04080F), Color(0xFF010203))))
        drawRect(Brush.radialGradient(listOf(accent.copy(alpha = 0.12f), Color.Transparent), center = Offset(w / 2, h * 0.42f), radius = u * 0.8f))

        drawGridFloor(accent, h * 0.66f, time * (0.15f + speed / 140f), glow)

        // RPM arc with digital speed in the middle.
        val c = Offset(w / 2, h * 0.43f)
        val r = u * 0.27f
        val start = 160f
        val total = 220f
        val rpmF = max(((rpm - rpmSpec.min) / (rpmSpec.max - rpmSpec.min)).toFloat().coerceIn(0f, 1f), sweep)
        drawArc(Color.White.copy(alpha = 0.07f), start, total, false, Offset(c.x - r, c.y - r), Size(r * 2, r * 2), style = Stroke(r * 0.07f, cap = StrokeCap.Butt))
        // Redline zones.
        val segs = 110
        for (i in 0 until segs) {
            val v = rpmSpec.min + (rpmSpec.max - rpmSpec.min) * (i + 0.5) / segs
            val lvl = rpmSpec.levelAt(v)
            if (lvl == Level.NORMAL) continue
            val rr = r * 1.1f
            drawArc(if (lvl == Level.CRITICAL) Tokens.Critical else Tokens.Warning, start + total * i / segs, total / segs + 0.4f, false, Offset(c.x - rr, c.y - rr), Size(rr * 2, rr * 2), style = Stroke(r * 0.03f))
        }
        // Segmented value arc.
        val lit = (rpmF * 44).toInt()
        for (i in 0 until 44) {
            val a0 = start + total * i / 44f
            val on = i < lit
            val lvl = rpmSpec.levelAt(rpmSpec.min + (rpmSpec.max - rpmSpec.min) * (i + 0.5) / 44)
            val col = if (lvl == Level.NORMAL) accent else if (lvl == Level.CRITICAL) Tokens.Critical else Tokens.Warning
            if (on && glow > 0f) drawArc(col.copy(alpha = 0.18f * glow), a0, total / 44f - 1.2f, false, Offset(c.x - r, c.y - r), Size(r * 2, r * 2), style = Stroke(r * 0.16f))
            drawArc(if (on) col else Color.White.copy(alpha = 0.05f), a0, total / 44f - 1.2f, false, Offset(c.x - r, c.y - r), Size(r * 2, r * 2), style = Stroke(r * 0.07f))
        }
        // Major ticks and ×1000 labels.
        val label = TextStyle(fontSize = (u * 0.028f).toSp(), color = Tokens.TextSecondary, fontWeight = FontWeight.SemiBold)
        var k = 0
        while (k <= rpmSpec.max) {
            val a = start + total * ((k - rpmSpec.min) / (rpmSpec.max - rpmSpec.min)).toFloat()
            drawLine(Color.White.copy(alpha = 0.6f), pol(c, r * 0.86f, a), pol(c, r * 0.92f, a), strokeWidth = 2f)
            centered(m, "${k / 1000}", pol(c, r * 0.77f, a), label)
            k += 1000
        }
        val spd = speedMetric.display(speed.toDouble(), imperial)
        val big = num.copy(fontSize = (u * 0.17f).toSp(), color = Tokens.TextPrimary, shadow = Shadow(accent.copy(alpha = 0.9f * glow), blurRadius = 40f * glow))
        centered(m, if (live.values.containsKey(Cockpit.SPEED)) "%.0f".format(spd) else "—", Offset(c.x, c.y - u * 0.01f), big)
        centered(m, speedMetric.unit(imperial).uppercase(), Offset(c.x, c.y + u * 0.09f), TextStyle(fontSize = (u * 0.03f).toSp(), color = accent, fontWeight = FontWeight.Bold, letterSpacing = 3.sp))
        centered(
            m, if (live.values.containsKey(Cockpit.RPM)) "%.0f RPM".format(rpm) else "— RPM",
            Offset(c.x, c.y + u * 0.15f), num.copy(fontSize = (u * 0.045f).toSp(), color = Tokens.TextSecondary),
        )

        // Tapes.
        val tapeH = h * 0.46f
        val tapeTop = h * 0.22f
        drawTape(
            m, num, accent, glow,
            left = w * 0.04f, top = tapeTop, width = u * 0.14f, height = tapeH,
            value = spd, span = if (imperial) 50.0 else 80.0, step = 10.0,
            title = "SPD", unit = speedMetric.unit(imperial), alignRight = false, valid = live.values.containsKey(Cockpit.SPEED),
        )
        val ect = coolMetric.display(coolant.toDouble(), imperial)
        drawTape(
            m, num, coolTapeColor(coolSpec, coolant.toDouble(), accent), glow,
            left = w * 0.96f - u * 0.14f, top = tapeTop, width = u * 0.14f, height = tapeH,
            value = ect, span = if (imperial) 60.0 else 35.0, step = if (imperial) 10.0 else 5.0,
            title = "ECT", unit = coolMetric.unit(imperial), alignRight = true, valid = live.values.containsKey(Cockpit.COOLANT),
        )

        // Bottom readouts.
        val boxes = Cockpit.readouts.mapNotNull { key -> Metrics.get(key)?.let { it to live.values[key] } }
        val bw = (w * 0.9f) / boxes.size.coerceAtLeast(1)
        val by = h * 0.8f
        boxes.forEachIndexed { i, (metric, value) ->
            val x = w * 0.05f + i * bw
            val spec = WidgetSpec.forMetric(metric, WidgetType.DIGITAL)
            val lvl = value?.let { spec.status(it, metric).level } ?: Level.NORMAL
            val edge = when (lvl) {
                Level.NORMAL -> accent
                Level.WARNING -> Tokens.Warning
                Level.CRITICAL -> Tokens.Critical
            }
            val rect = Size(bw - u * 0.02f, h * 0.11f)
            drawRoundRect(Color(0xCC0B0D11), Offset(x, by), rect, CornerRadius(12f, 12f))
            drawRoundRect(edge.copy(alpha = 0.55f), Offset(x, by), rect, CornerRadius(12f, 12f), style = Stroke(1.5f))
            centered(m, metric.short, Offset(x + rect.width / 2, by + rect.height * 0.27f), TextStyle(fontSize = (u * 0.024f).toSp(), color = Tokens.TextSecondary, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp))
            val text = value?.let {
                val d = metric.display(it, imperial)
                fmt(d, metric.decimals(spec.min, spec.max)) + " " + metric.unit(imperial)
            } ?: "—"
            centered(m, text, Offset(x + rect.width / 2, by + rect.height * 0.66f), num.copy(fontSize = (u * 0.04f).toSp(), color = Tokens.TextPrimary))
            if (lvl != Level.NORMAL) {
                centered(m, "⚠", Offset(x + rect.width - 16f, by + 16f), TextStyle(fontSize = 12.sp, color = edge))
            }
        }

        // Status line: live dot, clock, check-engine.
        val topY = h * 0.135f
        val liveCol = if (live.running) accent else Tokens.TextMuted
        drawCircle(liveCol, u * 0.008f, Offset(w * 0.06f, topY))
        drawText(m.measure(if (live.running) "LIVE" else "STANDBY", TextStyle(fontSize = (u * 0.026f).toSp(), color = liveCol, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)), topLeft = Offset(w * 0.06f + u * 0.02f, topY - u * 0.018f))
        centered(m, clock.value.format(DateTimeFormatter.ofPattern("HH:mm")), Offset(w / 2, topY), num.copy(fontSize = (u * 0.045f).toSp(), color = Tokens.TextPrimary))
        if ((live.values[Metrics.MIL] ?: 0.0) >= 0.5) {
            val l = m.measure("⚠ CHECK ENGINE", TextStyle(fontSize = (u * 0.026f).toSp(), color = Color(0xFF0B0B0B), fontWeight = FontWeight.Bold))
            val px = w * 0.94f - l.size.width - 24f
            drawRoundRect(Tokens.Warning, Offset(px, topY - l.size.height / 2f - 6f), Size(l.size.width + 24f, l.size.height + 12f), CornerRadius(40f, 40f))
            drawText(l, topLeft = Offset(px + 12f, topY - l.size.height / 2f))
        }

        drawBrackets(accent, glow, u)
        // Scanlines.
        val gap = 3.dp.toPx()
        var y = 0f
        while (y < h) {
            drawLine(Color.Black.copy(alpha = 0.16f), Offset(0f, y), Offset(w, y), strokeWidth = 1f)
            y += gap
        }
    }
}

private fun coolTapeColor(spec: WidgetSpec, v: Double, accent: Color): Color = when (spec.levelAt(v)) {
    Level.NORMAL -> accent
    Level.WARNING -> Tokens.Warning
    Level.CRITICAL -> Tokens.Critical
}

private fun pol(c: Offset, r: Float, deg: Float): Offset {
    val rad = deg * PI.toFloat() / 180f
    return Offset(c.x + r * cos(rad), c.y + r * sin(rad))
}

private fun DrawScope.centered(m: TextMeasurer, text: String, at: Offset, style: TextStyle) {
    val l = m.measure(text, style)
    drawText(l, topLeft = Offset(at.x - l.size.width / 2f, at.y - l.size.height / 2f))
}

/** Perspective grid floor converging on a vanishing point; [scroll] moves the rows toward the viewer. */
private fun DrawScope.drawGridFloor(accent: Color, horizon: Float, scroll: Float, glow: Float) {
    val w = size.width
    val h = size.height
    val vp = Offset(w / 2, horizon)
    drawRect(Brush.verticalGradient(listOf(Color.Transparent, accent.copy(alpha = 0.06f)), startY = horizon, endY = h), topLeft = Offset(0f, horizon), size = Size(w, h - horizon))
    drawLine(accent.copy(alpha = 0.55f * (0.5f + glow / 2)), Offset(0f, horizon), Offset(w, horizon), strokeWidth = 2f)
    clipRect(top = horizon) {
        for (i in -12..12) {
            val bottomX = w / 2 + i * w * 0.12f
            drawLine(accent.copy(alpha = 0.18f), vp, Offset(bottomX, h), strokeWidth = 1.2f)
        }
        val rows = 10
        val phase = scroll % 1f
        for (j in 0 until rows) {
            val t = ((j + phase) / rows)
            val y = horizon + (h - horizon) * t.pow(2.2f)
            drawLine(accent.copy(alpha = 0.08f + 0.22f * t), Offset(0f, y), Offset(w, y), strokeWidth = 1.2f)
        }
    }
}

/** Vertical scrolling scale with a glowing pointer box holding the current value. */
private fun DrawScope.drawTape(
    m: TextMeasurer,
    num: TextStyle,
    color: Color,
    glow: Float,
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    value: Double,
    span: Double,
    step: Double,
    title: String,
    unit: String,
    alignRight: Boolean,
    valid: Boolean,
) {
    val cy = top + height / 2
    val pxPerUnit = height / span
    drawRoundRect(Color(0x660B0D11), Offset(left, top), Size(width, height), CornerRadius(10f, 10f))
    drawRoundRect(color.copy(alpha = 0.25f), Offset(left, top), Size(width, height), CornerRadius(10f, 10f), style = Stroke(1.2f))
    val small = TextStyle(fontSize = (width * 0.16f).toSp(), color = Tokens.TextSecondary)
    clipRect(left, top, left + width, top + height) {
        val lo = value - span / 2
        var t = floor(lo / (step / 2)) * (step / 2)
        while (t <= value + span / 2) {
            val y = (cy - (t - value) * pxPerUnit).toFloat()
            val major = abs(t / step - Math.round(t / step)) < 1e-6
            val len = if (major) width * 0.22f else width * 0.12f
            val x0 = if (alignRight) left + 6f else left + width - 6f - len
            drawLine(Color.White.copy(alpha = if (major) 0.7f else 0.35f), Offset(x0, y), Offset(x0 + len, y), strokeWidth = if (major) 2f else 1f)
            // Labels under the pointer box would peek out around it; skip them.
            if (major && abs(y - cy) > height * 0.1f) {
                val l = m.measure("%.0f".format(t), small)
                val tx = if (alignRight) left + len + 12f else left + width - len - 12f - l.size.width
                drawText(l, topLeft = Offset(tx, y - l.size.height / 2f))
            }
            t += step / 2
        }
    }
    // Pointer box.
    val boxH = height * 0.14f
    val boxW = width * 1.05f
    val bx = if (alignRight) left - width * 0.05f else left
    if (glow > 0f) drawRoundRect(color.copy(alpha = 0.22f * glow), Offset(bx - 6f, cy - boxH / 2 - 6f), Size(boxW + 12f, boxH + 12f), CornerRadius(14f, 14f))
    drawRoundRect(Color(0xF0070A0F), Offset(bx, cy - boxH / 2), Size(boxW, boxH), CornerRadius(10f, 10f))
    drawRoundRect(color, Offset(bx, cy - boxH / 2), Size(boxW, boxH), CornerRadius(10f, 10f), style = Stroke(2.5f))
    // Shrink the readout until it fits the box (wide fonts such as Orbitron need it).
    val readout = if (valid) "%.0f".format(value) else "—"
    var px = boxH * 0.55f
    var big = num.copy(fontSize = px.toSp(), color = Tokens.TextPrimary, shadow = Shadow(color.copy(alpha = 0.8f * glow), blurRadius = 18f * glow))
    while (px > 8f && m.measure(readout, big).size.width > boxW * 0.86f) {
        px *= 0.9f
        big = big.copy(fontSize = px.toSp())
    }
    centered(m, readout, Offset(bx + boxW / 2, cy), big)
    val cap = TextStyle(fontSize = (width * 0.15f).toSp(), color = color, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
    centered(m, title, Offset(left + width / 2, top - width * 0.18f), cap)
    centered(m, unit, Offset(left + width / 2, top + height + width * 0.16f), small)
}

private fun DrawScope.drawBrackets(accent: Color, glow: Float, u: Float) {
    val len = u * 0.07f
    val inset = u * 0.03f
    val sw = 3f
    val corners = listOf(
        Offset(inset, inset) to Pair(1f, 1f),
        Offset(size.width - inset, inset) to Pair(-1f, 1f),
        Offset(inset, size.height - inset) to Pair(1f, -1f),
        Offset(size.width - inset, size.height - inset) to Pair(-1f, -1f),
    )
    for ((p, d) in corners) {
        val path = Path().apply {
            moveTo(p.x + d.first * len, p.y)
            lineTo(p.x, p.y)
            lineTo(p.x, p.y + d.second * len)
        }
        if (glow > 0f) drawPath(path, accent.copy(alpha = 0.25f * glow), style = Stroke(sw * 4, cap = StrokeCap.Round))
        drawPath(path, accent, style = Stroke(sw, cap = StrokeCap.Round))
    }
}
