package com.ltp.autodocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoDockingCoreTest {

    @Test
    fun padClassify_allOffOnFlatDesk() {
        val r = PadFootSensor.classify(intArrayOf(1200, 1400, 1500, 1750), padThresh = 2400)
        assertEquals(PadContact.ALL_OFF, r.contact)
        assertEquals(0, r.onCount)
        assertEquals("--/--/--/--", r.tag())
    }

    @Test
    fun padClassify_bothHeelsOnPad() {
        val r = PadFootSensor.classify(intArrayOf(2949, 1451, 1446, 3198), padThresh = 2700)
        assertEquals(PadContact.BOTH_HEELS, r.contact)
        assertEquals(2, r.onCount)
        assertTrue(r.la && r.ra && !r.lf && !r.rf)
        assertEquals("LA/--/--/RA", r.tag())
    }

    @Test
    fun padClassify_singleSideStraddle() {
        val left = PadFootSensor.classify(intArrayOf(2919, 3007, 1359, 1579), padThresh = 2650)
        assertEquals(PadContact.LEFT_ONLY, left.contact)
        assertTrue(left.la && left.lf && !left.ra)

        val right = PadFootSensor.classify(intArrayOf(1300, 1400, 1350, 3220), padThresh = 2700)
        assertEquals(PadContact.RIGHT_ONLY, right.contact)
        assertTrue(right.ra && !right.la)
    }

    @Test
    fun padClassify_allFourOnPad() {
        val r = PadFootSensor.classify(intArrayOf(2976, 3123, 3018, 3206), padThresh = 2700)
        assertEquals(PadContact.ALL_ON, r.contact)
        assertEquals(4, r.onCount)
        assertEquals("LA/LF/RF/RA", r.tag())
    }

    @Test
    fun padClassify_lowContrastDarkDeskFallback() {
        val r = PadFootSensor.classify(intArrayOf(2950, 2980, 3010, 3050), padThresh = 2700, lowContrastDesk = true)
        assertEquals(PadContact.LOW_CONTRAST_BLIND, r.contact)
        assertEquals(0, r.onCount)
    }

    @Test
    fun calibrationProfile_defaultsSafeForGeneralHardware() {
        val p = CalibrationProfile()
        assertFalse(p.preferHardwareFiAg)
        assertTrue(p.enableIrCenterline)
        assertEquals(64, p.climbActionId)
        assertEquals(3, p.climbSpeed)
        assertFalse(p.hasCoilFingerprint())
    }

    @Test
    fun houseBoltDetector_rejectsBlankAndUniformFrames() {
        val detector = HouseBoltDetector(640, 480)
        val blankDark = ByteArray(640 * 480) { 20 }
        val blankBright = ByteArray(640 * 480) { 220.toByte() }
        assertNull(detector.detect(blankDark))
        assertNull(detector.detect(blankBright))
    }
}
