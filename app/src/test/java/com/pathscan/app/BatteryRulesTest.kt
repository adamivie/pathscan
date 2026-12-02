package com.pathscan.app

import com.pathscan.app.dash.Level
import org.junit.Assert.assertEquals
import org.junit.Test

class BatteryRulesTest {
    @Test
    fun thresholds() {
        assertEquals(Level.NORMAL, BatteryRules.resting(12.65).level)
        assertEquals(Level.WARNING, BatteryRules.resting(12.3).level)
        assertEquals(Level.CRITICAL, BatteryRules.resting(11.9).level)
        assertEquals(Level.NORMAL, BatteryRules.cranking(10.4).level)
        assertEquals(Level.WARNING, BatteryRules.cranking(9.8).level)
        assertEquals(Level.CRITICAL, BatteryRules.cranking(9.1).level)
        assertEquals(Level.NORMAL, BatteryRules.charging(14.2).level)
        assertEquals(Level.WARNING, BatteryRules.charging(13.2).level)
        assertEquals(Level.CRITICAL, BatteryRules.charging(12.6).level)
        assertEquals(Level.CRITICAL, BatteryRules.charging(15.1).level)
    }
}
