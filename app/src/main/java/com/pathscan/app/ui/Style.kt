@file:OptIn(ExperimentalTextApi::class)

package com.pathscan.app.ui

import androidx.core.graphics.createBitmap
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pathscan.app.R
import kotlin.math.max
import kotlin.math.sin

// ------------------------------------------------------------------------------------- tokens

/** Fixed colors that never follow the theme. Status colors always ship with an icon and a word. */
object Tokens {
    val TextPrimary = Color(0xFFF2F5F8)
    val TextSecondary = Color(0xFFA8B4C4)
    val TextMuted = Color(0xFF6B7684)
    val Grid = Color(0xFF303030)
    val Axis = Color(0xFF474747)
    val Panel = Color(0xFF0B0D11)
    val PanelHigh = Color(0xFF181C23)

    val Good = Color(0xFF0AAC23)
    val Warning = Color(0xFFFBB315)
    val Serious = Color(0xFFF18A59)
    val Critical = Color(0xFFDC3C3D)

    /** Label ink on a filled status pill. */
    fun onStatus(c: Color): Color = if (c == Warning) Color(0xFF0B0B0B) else Color.White
}

// ------------------------------------------------------------------------------------- choices

enum class Backdrop(val label: String) {
    CARBON("Carbon fiber"),
    BLACK_GLASS("Black glass"),
    HUD("HUD particles"),
    MIDNIGHT("Midnight"),
    GRAPHITE("Graphite"),
    OLED("OLED black"),
}

/** Accent presets; each clears 3:1 contrast on the dark panel. A custom hue is also allowed. */
enum class AccentPreset(val label: String, val argb: Long) {
    CYAN("Cyan", 0xFF00D1FF),
    BLUE("Electric blue", 0xFF3B82F6),
    VIOLET("Violet", 0xFF8B5CF6),
    MAGENTA("Neon magenta", 0xFFFF2BD6),
    LIME("Lime", 0xFFA3E635),
    TEAL("Teal", 0xFF14B8A6),
}

/** Three-stop gradients along a gauge scale (ported from OpenVision). */
enum class GaugeGradient(val label: String) {
    ACCENT_GLOW("Accent glow"),
    ICE_TO_FIRE("Ice to fire"),
    SYNTHWAVE("Synthwave"),
    AURORA("Aurora"),
    EMBER("Ember"),
    SOLID("Solid accent");

    fun colors(accent: Color): List<Color> = when (this) {
        ACCENT_GLOW -> listOf(accent.copy(alpha = 0.35f), accent, Color.White)
        ICE_TO_FIRE -> listOf(Color(0xFF00D1FF), Color(0xFFFFC233), Color(0xFFFF3B3B))
        SYNTHWAVE -> listOf(Color(0xFF2F7BFF), Color(0xFF8B5CFF), Color(0xFFFF2BD6))
        AURORA -> listOf(Color(0xFF18E39A), Color(0xFF00D1FF), Color(0xFF8B5CFF))
        EMBER -> listOf(Color(0xFFFFC233), Color(0xFFFF7A1A), Color(0xFFFF3B3B))
        SOLID -> listOf(accent, accent, accent)
    }
}

enum class FontChoice(val label: String) {
    SYSTEM("System"),
    INTER("Inter"),
    ORBITRON("Orbitron"),
    RAJDHANI("Rajdhani"),
    EXO2("Exo 2"),
    AUDIOWIDE("Audiowide"),
    SHARE_TECH_MONO("Share Tech Mono");

    val family: FontFamily by lazy {
        when (this) {
            SYSTEM -> FontFamily.Default
            INTER -> FontFamily(Font(R.font.inter_regular, FontWeight.Normal), Font(R.font.inter_bold, FontWeight.Bold))
            ORBITRON -> variable(R.font.orbitron)
            RAJDHANI -> FontFamily(Font(R.font.rajdhani_medium, FontWeight.Normal), Font(R.font.rajdhani_bold, FontWeight.Bold))
            EXO2 -> variable(R.font.exo2)
            AUDIOWIDE -> FontFamily(Font(R.font.audiowide, FontWeight.Normal))
            SHARE_TECH_MONO -> FontFamily(Font(R.font.share_tech_mono, FontWeight.Normal))
        }
    }

    private fun variable(res: Int): FontFamily = FontFamily(
        Font(res, FontWeight.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(400))),
        Font(res, FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500))),
        Font(res, FontWeight.SemiBold, variationSettings = FontVariation.Settings(FontVariation.weight(600))),
        Font(res, FontWeight.Bold, variationSettings = FontVariation.Settings(FontVariation.weight(700))),
    )
}

/** Everything the user can customize about the look. Persisted by SettingsStore. */
@Immutable
data class AppStyle(
    val backdrop: Backdrop = Backdrop.CARBON,
    val accentArgb: Long = AccentPreset.CYAN.argb,
    val gradient: GaugeGradient = GaugeGradient.ACCENT_GLOW,
    /** 0 = no glow, 1 = maximum. */
    val glow: Float = 0.7f,
    /** Panel opacity: 0.3 = very see-through glass, 1 = solid. */
    val glass: Float = 0.78f,
    val cornerRadius: Int = 20,
    val animations: Boolean = true,
    val needleSweep: Boolean = true,
    val showPeak: Boolean = true,
    val imperial: Boolean = true,
    val uiFont: FontChoice = FontChoice.INTER,
    val numberFont: FontChoice = FontChoice.RAJDHANI,
) {
    val accent: Color get() = Color(accentArgb.toInt())
    val shape: RoundedCornerShape get() = RoundedCornerShape(cornerRadius.dp)
}

val LocalAppStyle = staticCompositionLocalOf { AppStyle() }

// ------------------------------------------------------------------------------------- theme

@Composable
fun PathScanTheme(style: AppStyle, content: @Composable () -> Unit) {
    val accent = style.accent
    val scheme = darkColorScheme(
        primary = accent,
        onPrimary = Color(0xFF041016),
        primaryContainer = accent.copy(alpha = 0.22f),
        onPrimaryContainer = Tokens.TextPrimary,
        secondary = accent,
        onSecondary = Color(0xFF041016),
        secondaryContainer = accent.copy(alpha = 0.18f),
        onSecondaryContainer = Tokens.TextPrimary,
        background = Color(0xFF050607),
        onBackground = Tokens.TextPrimary,
        surface = Tokens.Panel,
        onSurface = Tokens.TextPrimary,
        surfaceVariant = Tokens.PanelHigh,
        onSurfaceVariant = Tokens.TextSecondary,
        surfaceContainer = Color(0xFF101318),
        surfaceContainerHigh = Color(0xFF161A20),
        surfaceContainerHighest = Color(0xFF1C2129),
        outline = Tokens.Axis,
        outlineVariant = Tokens.Grid,
        error = Tokens.Critical,
        onError = Color.White,
    )
    val base = Typography()
    val f = style.uiFont.family
    val typography = Typography(
        displayLarge = base.displayLarge.copy(fontFamily = f),
        displayMedium = base.displayMedium.copy(fontFamily = f),
        displaySmall = base.displaySmall.copy(fontFamily = f),
        headlineLarge = base.headlineLarge.copy(fontFamily = f),
        headlineMedium = base.headlineMedium.copy(fontFamily = f),
        headlineSmall = base.headlineSmall.copy(fontFamily = f),
        titleLarge = base.titleLarge.copy(fontFamily = f, fontWeight = FontWeight.Bold),
        titleMedium = base.titleMedium.copy(fontFamily = f, fontWeight = FontWeight.SemiBold),
        titleSmall = base.titleSmall.copy(fontFamily = f),
        bodyLarge = base.bodyLarge.copy(fontFamily = f),
        bodyMedium = base.bodyMedium.copy(fontFamily = f),
        bodySmall = base.bodySmall.copy(fontFamily = f),
        labelLarge = base.labelLarge.copy(fontFamily = f, fontWeight = FontWeight.SemiBold),
        labelMedium = base.labelMedium.copy(fontFamily = f),
        labelSmall = base.labelSmall.copy(fontFamily = f),
    )
    CompositionLocalProvider(LocalAppStyle provides style) {
        MaterialTheme(colorScheme = scheme, typography = typography, content = content)
    }
}

/** Text style for big numeric readouts in the chosen number font. */
@Composable
fun numberStyle(): TextStyle = TextStyle(fontFamily = LocalAppStyle.current.numberFont.family, fontWeight = FontWeight.Bold)

// ------------------------------------------------------------------------------------- surfaces

/**
 * Smoked-glass panel: translucent fill, a soft top gloss, a hairline gradient border and an
 * accent-tinted shadow whose strength follows the glow setting.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    highlight: Color? = null,
    padding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val style = LocalAppStyle.current
    val shape = style.shape
    val tint = highlight ?: style.accent
    val glowAlpha = 0.18f + 0.5f * style.glow * (if (highlight != null) 1f else 0.5f)
    Box(
        modifier
            .shadow(
                elevation = (6 + 14 * style.glow).dp,
                shape = shape,
                ambientColor = tint.copy(alpha = glowAlpha),
                spotColor = tint.copy(alpha = glowAlpha),
            )
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    listOf(Tokens.PanelHigh.copy(alpha = style.glass), Tokens.Panel.copy(alpha = style.glass)),
                ),
            )
            .drawWithContent {
                drawContent()
                // Gloss across the top third, like light on smoked glass.
                drawRect(
                    Brush.verticalGradient(
                        0f to Color.White.copy(alpha = 0.07f),
                        0.35f to Color.White.copy(alpha = 0.0f),
                    ),
                )
            }
            .border(
                1.dp,
                Brush.verticalGradient(
                    listOf(
                        (highlight ?: Color.White).copy(alpha = if (highlight != null) 0.55f else 0.16f),
                        Color.White.copy(alpha = 0.03f),
                    ),
                ),
                shape,
            ),
    ) {
        CompositionLocalProvider(LocalContentColor provides Tokens.TextPrimary) {
            Column(Modifier.padding(padding), content = content)
        }
    }
}

// ------------------------------------------------------------------------------------- backdrops

@Composable
fun AppBackdrop(style: AppStyle, modifier: Modifier = Modifier) {
    val density = LocalDensity.current.density
    val carbon = remember(density) { carbonBrush(density) }
    val animate = style.animations && style.backdrop == Backdrop.HUD
    val time = if (animate) {
        val t = rememberInfiniteTransition(label = "backdrop")
        val v by t.animateFloat(0f, 1000f, infiniteRepeatable(tween(1_000_000, easing = LinearEasing), RepeatMode.Restart), label = "t")
        v
    } else {
        0f
    }
    Canvas(modifier) {
        when (style.backdrop) {
            Backdrop.CARBON -> drawCarbon(carbon)
            Backdrop.BLACK_GLASS -> drawBlackGlass(style.accent)
            Backdrop.HUD -> drawHud(style.accent, time)
            Backdrop.MIDNIGHT -> drawRect(Brush.verticalGradient(listOf(Color(0xFF070B18), Color(0xFF0B1430), Color(0xFF04060C))))
            Backdrop.GRAPHITE -> drawGraphite()
            Backdrop.OLED -> drawRect(Color.Black)
        }
    }
}

/** Small preview tile used by the style picker. */
@Composable
fun BackdropSwatch(backdrop: Backdrop, accent: Color, modifier: Modifier = Modifier) {
    AppBackdrop(AppStyle(backdrop = backdrop, accentArgb = accent.toArgb().toLong() and 0xFFFFFFFFL, animations = false), modifier)
}

private fun DrawScope.drawCarbon(brush: ShaderBrush) {
    drawRect(brush)
    // Light falloff so the weave reads as a surface, not wallpaper.
    drawRect(
        Brush.radialGradient(
            0f to Color.Black.copy(alpha = 0.27f),
            0.5f to Color.Black.copy(alpha = 0.47f),
            1f to Color.Black.copy(alpha = 0.78f),
            center = Offset(size.width * 0.35f, size.height * 0.25f),
            radius = max(size.width, size.height) * 0.9f,
        ),
    )
}

private fun DrawScope.drawBlackGlass(accent: Color) {
    drawRect(Brush.verticalGradient(listOf(Color(0xFF0A0C10), Color(0xFF050607), Color(0xFF020203))))
    drawRect(
        Brush.radialGradient(
            listOf(accent.copy(alpha = 0.16f), Color.Transparent),
            center = Offset(size.width * 0.5f, -size.height * 0.05f),
            radius = size.width * 0.9f,
        ),
    )
    // Diagonal reflection band.
    drawRect(
        Brush.linearGradient(
            0f to Color.Transparent,
            0.45f to Color.White.copy(alpha = 0.035f),
            0.5f to Color.White.copy(alpha = 0.06f),
            0.55f to Color.White.copy(alpha = 0.035f),
            1f to Color.Transparent,
            start = Offset(0f, 0f),
            end = Offset(size.width, size.height),
        ),
    )
}

private fun DrawScope.drawGraphite() {
    drawRect(Brush.verticalGradient(listOf(Color(0xFF1B1E23), Color(0xFF111317), Color(0xFF0A0B0D))))
    // Fine brushed-metal streaks.
    val step = 3.dp.toPx()
    var y = 0f
    var i = 0
    while (y < size.height) {
        val a = 0.012f + 0.02f * (((i * 2654435761L) shr 7) and 7) / 7f
        drawLine(Color.White.copy(alpha = a), Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
        y += step
        i++
    }
}

private fun DrawScope.drawHud(accent: Color, t: Float) {
    drawRect(Brush.verticalGradient(listOf(Color(0xFF020407), Color(0xFF06121A))))
    val scale = minOf(size.width, size.height)
    for (i in 0 until 70) {
        val h1 = hash(i * 3 + 1)
        val h2 = hash(i * 3 + 2)
        val h3 = hash(i * 3 + 3)
        val speed = 0.004f + 0.01f * h3
        val x = ((h1 + t * speed * 0.3f) % 1f) * size.width
        val y = ((h2 - t * speed + 10f) % 1f) * size.height
        val r = (0.8f + 2.2f * h3) * scale / 700f
        val twinkle = 0.35f + 0.35f * (1 + sin(t * (0.5f + h1) + i)) / 2f
        val c = if (i % 4 == 0) accent else Color(0xFFBFE9FF)
        drawCircle(c.copy(alpha = twinkle * 0.25f), r * 4, Offset(x, y))
        drawCircle(c.copy(alpha = twinkle), r, Offset(x, y))
    }
}

private fun hash(n: Int): Float {
    var x = n * 374761393 + 668265263
    x = (x xor (x ushr 13)) * 1274126177
    return ((x xor (x ushr 16)) and 0xFFFFFF) / 16777216f
}

/** A seamless 2x2 twill tile used as a repeating shader (ported from OpenVision). */
private fun carbonBrush(density: Float): ShaderBrush {
    val cell = max(6, (3.2f * density).toInt())
    val cells = 4
    val size = cell * cells
    val bmp = createBitmap(size, size)
    val c = android.graphics.Canvas(bmp)
    c.drawColor(android.graphics.Color.rgb(5, 6, 7))
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    fun tow(left: Float, top: Float, w: Float, h: Float, horizontal: Boolean) {
        for (dx in floatArrayOf(0f, -size.toFloat())) for (dy in floatArrayOf(0f, -size.toFloat())) {
            val r = RectF(left + dx, top + dy, left + dx + w, top + dy + h)
            r.inset(0.6f, 0.6f)
            val bright = if (horizontal) android.graphics.Color.rgb(58, 62, 70) else android.graphics.Color.rgb(36, 39, 45)
            paint.shader = LinearGradient(
                r.left, r.top,
                if (horizontal) r.left else r.right,
                if (horizontal) r.bottom else r.top,
                intArrayOf(
                    android.graphics.Color.rgb(8, 9, 11), android.graphics.Color.rgb(30, 33, 38), bright,
                    android.graphics.Color.rgb(22, 24, 28), android.graphics.Color.rgb(8, 9, 11),
                ),
                floatArrayOf(0f, 0.22f, 0.45f, 0.75f, 1f),
                Shader.TileMode.CLAMP,
            )
            c.drawRoundRect(r, 1.2f, 1.2f, paint)
        }
    }
    for (row in 0 until cells) for (col in 0 until cells) {
        when ((col + row) % cells) {
            0 -> tow((col * cell).toFloat(), (row * cell).toFloat(), (cell * 2).toFloat(), cell.toFloat(), true)
            2 -> tow((col * cell).toFloat(), (row * cell).toFloat(), cell.toFloat(), (cell * 2).toFloat(), false)
        }
    }
    return ShaderBrush(ImageShader(bmp.asImageBitmap(), TileMode.Repeated, TileMode.Repeated))
}
