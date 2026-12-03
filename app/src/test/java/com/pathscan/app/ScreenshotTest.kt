package com.pathscan.app

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.pathscan.app.dash.DashPresets
import com.pathscan.app.dash.DashWidget
import com.pathscan.app.dash.HudCanvas
import com.pathscan.app.dash.LiveState
import com.pathscan.app.dash.Metrics
import com.pathscan.app.dash.Series
import com.pathscan.app.ui.AccentPreset
import com.pathscan.app.ui.AppBackdrop
import com.pathscan.app.ui.AppStyle
import com.pathscan.app.ui.Backdrop
import com.pathscan.app.ui.FontChoice
import com.pathscan.app.ui.GaugeGradient
import com.pathscan.app.ui.GlassCard
import com.pathscan.app.ui.PathScanTheme
import com.pathscan.app.ui.StyleScreen
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Renders key screens to PNG under app/build/screenshots so the look can be reviewed without a
 * device. Not an assertion test: it fails only if a screen cannot be composed or drawn.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class ScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val now = 1_800_000_000_000L

    private fun series(base: Double, amp: Double, n: Int = 120) = Series(
        LongArray(n) { now - (n - it) * 500L },
        FloatArray(n) { (base + amp * kotlin.math.sin(it / 9.0) + amp * 0.3 * kotlin.math.sin(it / 2.3)).toFloat() },
    )

    private val live = LiveState(
        running = true,
        values = mapOf(
            0x0C to 3150.0, 0x0D to 87.0, 0x05 to 108.0, 0x04 to 46.0, 0x11 to 22.0, 0x0F to 31.0,
            0x06 to -3.1, 0x07 to 9.4, 0x08 to 4.7, 0x09 to 9.4, 0x10 to 18.2, 0x14 to 0.62, 0x18 to 0.31, 0x0E to 14.5,
            0x42 to 14.1, Metrics.ADAPTER_VOLTAGE to 12.2, Metrics.MIL to 1.0,
        ),
        peaks = mapOf(0x0C to 5200.0, 0x0D to 112.0, 0x05 to 110.0, 0x04 to 81.0),
        series = mapOf(
            0x10 to series(18.0, 7.0), 0x14 to series(0.5, 0.35), 0x18 to series(0.45, 0.35),
            0x05 to series(100.0, 6.0), Metrics.ADAPTER_VOLTAGE to series(12.4, 0.3), 0x42 to series(14.0, 0.2), 0x0E to series(14.0, 4.0),
        ),
        rateHz = 2.4,
    )

    private fun shoot(name: String, style: AppStyle, content: @Composable () -> Unit) {
        // Endless animations (pulses, HUD grid) never go idle; drive the clock by hand instead.
        rule.mainClock.autoAdvance = false
        rule.setContent {
            PathScanTheme(style) {
                Box(Modifier.fillMaxSize()) {
                    AppBackdrop(style, Modifier.fillMaxSize())
                    content()
                }
            }
        }
        rule.mainClock.advanceTimeBy(3_000)
        // captureToImage() waits for a new frame, which never arrives with the clock paused, so
        // draw the window's view hierarchy into a bitmap directly.
        val view = rule.activity.window.decorView
        val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { view.draw(android.graphics.Canvas(bmp)) }
        val dir = File("build/screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Composable
    private fun Page(index: Int) {
        val page = DashPresets.defaults()[index]
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            page.widgets.chunked(2).forEach { row ->
                if (row.size == 1 || row.any { it.wide }) {
                    row.forEach { spec -> GlassCard(Modifier.fillMaxWidth(), padding = 14.dp) { DashWidget(spec, live) } }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        row.forEach { spec -> GlassCard(Modifier.weight(1f), padding = 14.dp) { DashWidget(spec, live) } }
                    }
                }
            }
        }
    }

    @Test fun clusterCarbon() = shoot("cluster-carbon", AppStyle()) { Page(0) }

    @Test fun clusterGlassMagenta() = shoot(
        "cluster-blackglass-magenta",
        AppStyle(backdrop = Backdrop.BLACK_GLASS, accentArgb = AccentPreset.MAGENTA.argb, gradient = GaugeGradient.SYNTHWAVE, numberFont = FontChoice.ORBITRON),
    ) { Page(0) }

    @Test fun fuelHud() = shoot(
        "fuel-hud-lime",
        AppStyle(backdrop = Backdrop.HUD, accentArgb = AccentPreset.LIME.argb, uiFont = FontChoice.EXO2, numberFont = FontChoice.SHARE_TECH_MONO),
    ) { Page(1) }

    @Test fun temps() = shoot("temps-midnight", AppStyle(backdrop = Backdrop.MIDNIGHT, gradient = GaugeGradient.ICE_TO_FIRE)) { Page(2) }

    @Test fun cockpit() = shoot("cockpit-cyan", AppStyle()) { HudCanvas(live, Modifier.fillMaxSize()) }

    @Test fun cockpitViolet() = shoot("cockpit-violet", AppStyle(accentArgb = AccentPreset.VIOLET.argb, numberFont = FontChoice.ORBITRON)) {
        HudCanvas(live, Modifier.fillMaxSize())
    }

    @Test fun monitor() = shoot("can-monitor", AppStyle()) {
        val m = com.pathscan.core.CanMonitor()
        val t = now
        listOf("201 00 00 0F A0 00 00 00 00", "3B3 41 00 7F 05 00 00 00 00", "4B0 10 22 10 21 10 20 10 1F", "320 00 18 00 00 00 00 00 00").forEach { m.addLine(it, t - 5000) }
        m.mark()
        m.addLine("3B3 41 00 80 05 00 00 00 00", t - 200)
        m.addLine("320 00 19 00 00 00 00 00 00", t - 1500)
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            m.snapshot().forEach { e -> MonitorRowPreview(e, t) }
        }
    }

    @Test fun battery() = shoot("battery-test", AppStyle()) {
        val trace = (0 until 60).map { i -> i * 100L to (12.45 - if (i in 10..18) 2.3 * kotlin.math.sin((i - 10) / 8.0 * Math.PI) else 0.0) }
        BatteryContent(
            ScannerController.BatteryState(current = 14.21, resting = 12.47, crankMin = 9.82, charging = 14.21, trace = trace),
            idle = true, onStep = {}, onReset = {}, modifier = Modifier.fillMaxSize(),
        )
    }

    @Test fun style() = shoot("style-screen", AppStyle(backdrop = Backdrop.GRAPHITE)) {
        StyleScreen(
            AppStyle(backdrop = Backdrop.GRAPHITE), onChange = {},
            behavior = Behavior(lastAdapterName = "OBDLink MX+ 60502"), onBehaviorChange = {},
            modifier = Modifier.fillMaxSize(),
        )
    }

    @Test fun codes() = shoot("engine-codes", AppStyle()) {
        Column(Modifier.fillMaxSize().padding(14.dp)) {
            GlassCard(Modifier.fillMaxWidth(), padding = 16.dp) {
                androidx.compose.material3.Text(
                    "Stored codes · 5", fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                )
                fun d(code: String, status: Int? = null) = com.pathscan.core.Dtc(code, intArrayOf(), status)
                DtcRowPreview(d("P0171"), "System Too Lean (Bank 1)", "Ford")
                DtcRowPreview(d("P0300"), "Random / Multiple Cylinder Misfire Detected", "Ford")
                DtcRowPreview(d("P0420"), "Catalyst System Efficiency Below Threshold (Bank 1)", "Ford")
                DtcRowPreview(d("U0100", 0x28), "Lost Communication With ECM/PCM", "Ford")
                DtcRowPreview(d("B0001", 0x8B), "Driver Frontal Stage 1 Deployment Control", "Ford")
            }
        }
    }

    @Test fun dashSynthwave() = shoot(
        "dash-synthwave",
        AppStyle(backdrop = Backdrop.BLACK_GLASS, accentArgb = AccentPreset.MAGENTA.argb, gradient = GaugeGradient.SYNTHWAVE, numberFont = FontChoice.ORBITRON),
    ) { Page(1) }

    @Test fun cockpitLime() = shoot(
        "cockpit-lime",
        AppStyle(backdrop = Backdrop.HUD, accentArgb = AccentPreset.LIME.argb, numberFont = FontChoice.SHARE_TECH_MONO),
    ) { HudCanvas(live, Modifier.fillMaxSize()) }

    @Test fun clusterIce() = shoot(
        "cluster-ice",
        AppStyle(backdrop = Backdrop.MIDNIGHT, accentArgb = AccentPreset.VIOLET.argb, gradient = GaugeGradient.ICE_TO_FIRE),
    ) { Page(2) }
}
