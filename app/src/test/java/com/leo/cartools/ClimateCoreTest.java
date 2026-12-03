package com.leo.cartools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * ClimateCore 状态机测试。
 *
 * 判定方式（渐进式）：
 *   速度越过裕度线（阈值±带宽±5）→ 立即切换
 *   速度落在边缘区（越界但未达裕度线）→ 需持续确认：
 *     · 切内用「切内确认」（默认 0 = 立即，防尾气优先）
 *     · 切外用「切外确认」（默认 3 秒，过滤走走停停）
 */
public class ClimateCoreTest {

    private static final long T0 = 10_000L;

    private static ClimateCore enabled() {
        ClimateCore c = new ClimateCore();
        c.setEnabled(true);
        return c;
    }

    /** 从 start 起每秒喂一次同一速度，共 seconds+1 次，返回最后一次判定 */
    private static ClimateCore.Decision feed(ClimateCore c, long start, int seconds, float speed) {
        ClimateCore.Decision last = null;
        for (int i = 0; i <= seconds; i++) {
            last = c.update(start + i * 1000L, speed, true);
        }
        return last;
    }

    // ---------- 切内：激进 ----------

    @Test
    public void hardStopImmediateInside() {
        ClimateCore c = enabled();
        ClimateCore.Decision d = c.update(T0, 5f, true);   // 低于裕度线 15
        assertTrue(d.shouldSwitch());
        assertEquals(ClimateCore.Mode.INSIDE, d.mode);
        assertEquals(ClimateCore.Reason.STOPPED, d.reason);
    }

    @Test
    public void creepAt10ImmediateInside() {
        ClimateCore c = enabled();
        assertTrue(c.update(T0, 10f, true).shouldSwitch());
        assertEquals(ClimateCore.Mode.INSIDE, c.getMode());
    }

    @Test
    public void edgeZoneInsideImmediateByDefault() {
        // 18 落在边缘区 15~20，但切内确认默认 0 → 立即切
        ClimateCore c = enabled();
        ClimateCore.Decision d = c.update(T0, 18f, true);
        assertTrue(d.shouldSwitch());
        assertEquals(ClimateCore.Mode.INSIDE, d.mode);
    }

    @Test
    public void edgeZoneInsideHonorsConfirmIn() {
        ClimateCore c = enabled();
        c.setConfirmInMs(3_000L);
        // 18：15 < 18 < 20，需持续 3 秒
        assertFalse(c.update(T0, 18f, true).shouldSwitch());
        assertFalse(c.update(T0 + 1_000L, 18f, true).shouldSwitch());
        assertFalse(c.update(T0 + 2_000L, 18f, true).shouldSwitch());
        ClimateCore.Decision d = c.update(T0 + 3_000L, 18f, true);
        assertTrue(d.shouldSwitch());
        assertEquals(ClimateCore.Mode.INSIDE, d.mode);
    }

    // ---------- 切外：稳 ----------

    @Test
    public void hardAccelerateImmediateOutside() {
        ClimateCore c = enabled();
        c.seedMode(ClimateCore.Mode.INSIDE);
        ClimateCore.Decision d = c.update(T0, 40f, true);   // 超过裕度线 35
        assertTrue(d.shouldSwitch());
        assertEquals(ClimateCore.Mode.OUTSIDE, d.mode);
        assertEquals(ClimateCore.Reason.MOVING, d.reason);
    }

    @Test
    public void edgeZoneOutsideWaitsDefaultThreeSeconds() {
        ClimateCore c = enabled();
        c.seedMode(ClimateCore.Mode.INSIDE);
        // 32 落在边缘区 30~35，切外确认默认 3 秒
        for (int i = 0; i < 3; i++) {
            assertFalse("i=" + i, c.update(T0 + i * 1000L, 32f, true).shouldSwitch());
        }
        ClimateCore.Decision d = c.update(T0 + 3_000L, 32f, true);
        assertTrue(d.shouldSwitch());
        assertEquals(ClimateCore.Mode.OUTSIDE, d.mode);
    }

    @Test
    public void shortBurstOutsideDoesNotSwitch() {
        ClimateCore c = enabled();
        c.seedMode(ClimateCore.Mode.INSIDE);
        c.setConfirmOutMs(6_000L);          // 用长确认窗模拟"短促越界"
        // 32 持续 2 秒后回落到迟滞区，计时清零
        assertFalse(feed(c, T0, 2, 32f).shouldSwitch());
        assertFalse(c.update(T0 + 3_000L, 25f, true).shouldSwitch());
        // 再持续 2 秒（累计不够 6 秒连续），仍不切
        assertFalse(feed(c, T0 + 4_000L, 2, 32f).shouldSwitch());
        assertEquals(ClimateCore.Mode.INSIDE, c.getMode());
    }

    @Test
    public void zeroConfirmOutSwitchesImmediately() {
        ClimateCore c = enabled();
        c.seedMode(ClimateCore.Mode.INSIDE);
        c.setConfirmOutMs(0L);
        ClimateCore.Decision d = c.update(T0, 32f, true);
        assertTrue(d.shouldSwitch());
        assertEquals(ClimateCore.Mode.OUTSIDE, d.mode);
    }

    @Test
    public void confirmInAndOutAreIndependent() {
        ClimateCore c = enabled();          // 切内 0 / 切外 3 秒
        assertEquals(0L, c.getConfirmInMs());
        assertEquals(3_000L, c.getConfirmOutMs());

        c.setConfirmInMs(5_000L);           // 只改切内
        assertEquals(5_000L, c.getConfirmInMs());
        assertEquals(3_000L, c.getConfirmOutMs());
    }

    // ---------- 迟滞 / 驻留 ----------

    @Test
    public void hysteresisBandKeepsCurrentState() {
        ClimateCore c = enabled();
        assertFalse(feed(c, T0, 20, 25f).shouldSwitch());
        assertEquals(ClimateCore.Mode.OUTSIDE, c.getMode());

        c.seedMode(ClimateCore.Mode.INSIDE);
        assertFalse(feed(c, 60_000L, 20, 25f).shouldSwitch());
        assertEquals(ClimateCore.Mode.INSIDE, c.getMode());
    }

    @Test
    public void minDwellBlocksImmediateReverse() {
        ClimateCore c = enabled();
        ClimateCore.Decision d0 = c.update(T0, 0f, true);   // 急停立即切内
        assertTrue(d0.shouldSwitch());
        assertEquals(ClimateCore.Mode.INSIDE, c.getMode());

        ClimateCore.Decision d = c.update(T0 + 5_000L, 60f, true);
        assertFalse(d.shouldSwitch());
        assertEquals(ClimateCore.Reason.MIN_DWELL, d.reason);

        ClimateCore.Decision d2 = c.update(T0 + 34_000L, 60f, true);
        assertTrue(d2.shouldSwitch());
        assertEquals(ClimateCore.Mode.OUTSIDE, d2.mode);
    }

    // ---------- 让行 ----------

    @Test
    public void autoModeSuspends() {
        ClimateCore c = enabled();
        c.setAutoOn(true);
        for (int i = 0; i < 10; i++) {
            ClimateCore.Decision d = c.update(T0 + i * 1000L, 0f, true);
            assertFalse(d.shouldSwitch());
            assertEquals(ClimateCore.Reason.AUTO_ON, d.reason);
        }
    }

    @Test
    public void defrostSuspends() {
        ClimateCore c = enabled();
        c.setDefrostOn(true);
        for (int i = 0; i < 10; i++) {
            ClimateCore.Decision d = c.update(T0 + i * 1000L, 0f, true);
            assertFalse(d.shouldSwitch());
            assertEquals(ClimateCore.Reason.DEFROST_ON, d.reason);
        }
    }

    @Test
    public void parkedGearSuspends() {
        int[] parked = {4, 2};   // P / R（N 允许切换：用户有 N 档滑行习惯）
        for (int g : parked) {
            ClimateCore c = enabled();
            c.setGear(g);
            ClimateCore.Decision d = feed(c, T0, 5, 0f);
            assertFalse("gear=" + g, d.shouldSwitch());
            assertEquals("gear=" + g, ClimateCore.Reason.PARKED, d.reason);
        }
    }

    @Test
    public void neutralGearDoesNotSuspend() {
        ClimateCore c = enabled();
        c.setGear(1);
        assertTrue(c.update(T0, 0f, true).shouldSwitch());
        assertEquals(ClimateCore.Mode.INSIDE, c.getMode());
    }

    @Test
    public void driveAndManualGearDoNotSuspend() {
        int[] driving = {8, 12};    // D / M
        for (int g : driving) {
            ClimateCore c = enabled();
            c.setGear(g);
            ClimateCore.Decision d = c.update(T0, 0f, true);
            assertTrue("gear=" + g, d.shouldSwitch());
            assertEquals("gear=" + g, ClimateCore.Mode.INSIDE, d.mode);
        }
    }

    @Test
    public void unknownGearDoesNotSuspend() {
        ClimateCore c = enabled();
        c.setGear(-1);
        assertTrue(c.update(T0, 0f, true).shouldSwitch());
    }

    @Test
    public void disabledSuspends() {
        ClimateCore c = new ClimateCore();   // 默认关闭
        for (int i = 0; i < 10; i++) {
            ClimateCore.Decision d = c.update(T0 + i * 1000L, 0f, true);
            assertFalse(d.shouldSwitch());
            assertEquals(ClimateCore.Reason.DISABLED, d.reason);
        }
    }

    @Test
    public void gpsLossKeepsStateAndReportsLost() {
        ClimateCore c = enabled();
        c.update(T0, 25f, true);

        ClimateCore.Decision last = null;
        for (int i = 1; i <= 40; i++) {
            last = c.update(T0 + i * 1000L, 0f, false);
            assertFalse(last.shouldSwitch());
        }
        assertEquals(ClimateCore.Reason.GPS_LOST, last.reason);
    }

    // ---------- 参数钳制 ----------

    @Test
    public void thresholdClampedToRange() {
        ClimateCore c = enabled();
        c.setThreshold(5);
        assertEquals(ClimateCore.MIN_THRESHOLD, c.getThreshold());
        c.setThreshold(100);
        assertEquals(ClimateCore.MAX_THRESHOLD, c.getThreshold());
    }

    @Test
    public void confirmClampedToRange() {
        ClimateCore c = enabled();
        c.setConfirmInMs(-1L);
        assertEquals(ClimateCore.MIN_CONFIRM_MS, c.getConfirmInMs());
        c.setConfirmInMs(999_000L);
        assertEquals(ClimateCore.MAX_CONFIRM_MS, c.getConfirmInMs());

        c.setConfirmOutMs(-5L);
        assertEquals(ClimateCore.MIN_CONFIRM_MS, c.getConfirmOutMs());
        c.setConfirmOutMs(999_000L);
        assertEquals(ClimateCore.MAX_CONFIRM_MS, c.getConfirmOutMs());
    }

    @Test
    public void hysteresisClampedToRange() {
        ClimateCore c = enabled();
        c.setHysteresis(0);
        assertEquals(ClimateCore.MIN_HYSTERESIS, c.getHysteresis());
        c.setHysteresis(99);
        assertEquals(ClimateCore.MAX_HYSTERESIS, c.getHysteresis());
    }

    @Test
    public void thresholdChangeShiftsBoundaries() {
        ClimateCore c = enabled();
        c.setThreshold(35);   // 边缘下限 30，裕度线 25；边缘上限 40，裕度线 45
        assertFalse(feed(c, T0, 10, 32f).shouldSwitch());
        c.seedMode(ClimateCore.Mode.INSIDE);
        assertTrue(c.update(60_000L, 45f, true).shouldSwitch());
    }

    @Test
    public void customHysteresisShiftsBoundaries() {
        ClimateCore c = enabled();          // 阈值 25，带宽 10 → 切内 ≤15，切外 ≥35，裕度线 10/40
        c.setHysteresis(10);
        // 18 落在迟滞区 15~35 内，不切
        assertFalse(feed(c, T0, 10, 18f).shouldSwitch());
        // 14 低于下限 15 但高于裕度线 10 → 边缘区，切内确认 0 → 立即切
        ClimateCore.Decision d = c.update(60_000L, 14f, true);
        assertTrue(d.shouldSwitch());
        assertEquals(ClimateCore.Mode.INSIDE, d.mode);
    }

    @Test
    public void manualOverrideOccupiesDwell() {
        ClimateCore c = enabled();
        c.seedMode(ClimateCore.Mode.INSIDE);
        c.onManualOverride(T0);
        ClimateCore.Decision d = c.update(T0 + 20_000L, 60f, true);
        assertFalse(d.shouldSwitch());
        assertEquals(ClimateCore.Reason.MIN_DWELL, d.reason);
    }
}
