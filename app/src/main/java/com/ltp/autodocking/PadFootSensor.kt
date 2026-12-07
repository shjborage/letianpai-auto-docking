package com.ltp.autodocking

enum class PadContact {
    UNKNOWN,
    LOW_CONTRAST_BLIND, // Dark desk/mat (insufficient optical contrast vs black pad) -> distance/current mode
    ALL_OFF,            // 0/4 on pad -> confirmed flat desk
    ALL_ON,             // 4/4 on pad -> squarely on black pad
    THREE_ON,           // 3/4 on pad
    BOTH_HEELS,         // LA && RA (both rear heels cleared 3mm lip)
    LEFT_ONLY,          // LA && !RA
    RIGHT_ONLY,         // RA && !LA
    FRONT_ONLY          // (LF || RF) && !LA && !RA
}

data class PadReading(
    val raw: IntArray?,
    val la: Boolean,
    val lf: Boolean,
    val rf: Boolean,
    val ra: Boolean,
    val onCount: Int,
    val padThresh: Int,
    val contact: PadContact
) {
    fun tag(): String =
        "${if (la) "LA" else "--"}/${if (lf) "LF" else "--"}/${if (rf) "RF" else "--"}/${if (ra) "RA" else "--"}"

    fun rawStr(): String = raw?.joinToString(",") ?: "-"
}

/**
 * 4-corner foot-bottom optical pad classifier.
 * Verified 4-channel hardware ADC order:
 *   [0] = LeftAfter (LA), [1] = LeftFront (LF), [2] = RightFront (RF), [3] = RightAfter (RA).
 * Matte-black charging pad produces HIGH ADC (~2800-3300) vs desk (~1200-1900).
 */
class PadFootSensor(
    private val mcu: McuSerialBridge,
    private val profile: CalibrationProfile
) {
    var deskMax: Int = 1750
        private set
    var padThresh: Int = if (profile.padThreshOverride in 1800..3200) profile.padThreshOverride else 2550
        private set
    var lowContrastDesk: Boolean = false
        private set

    fun calibrateFlatDesk(): IntArray? {
        lowContrastDesk = false
        val c = mcu.readCliffAdc()
        if (c != null) {
            // Use sorted channels so a single toe grazing the black charging pad (e.g. [1307,3203,1401,1872])
            // NEVER fools calibrateFlatDesk() into thinking the entire desk is matte-black!
            val sorted = c.sorted()
            val expectedPadMin = if (profile.hasCoilFingerprint()) {
                minOf(profile.coilCliffLa, profile.coilCliffLf, profile.coilCliffRf, profile.coilCliffRa)
            } else 2850

            // Only treat desk as truly dark/low-contrast if at least 3 of 4 corners read dark (sorted[1] close to pad)
            if (profile.padThreshOverride !in 1800..3200 && (expectedPadMin - sorted[1]) < 420) {
                deskMax = sorted[3]
                lowContrastDesk = true
                padThresh = (expectedPadMin - 150).coerceAtLeast(2650)
                return c
            }

            // Exclude any single pad-grazing outlier (> expectedPadMin - 300) when computing desk baseline
            val cleanDesk = sorted.filter { it < expectedPadMin - 300 }
            deskMax = cleanDesk.maxOrNull() ?: sorted[2]

            if (profile.padThreshOverride in 1800..3200) {
                padThresh = profile.padThreshOverride
            } else {
                padThresh = if (profile.hasCoilFingerprint() && expectedPadMin > deskMax + 420) {
                    ((deskMax + expectedPadMin) / 2).coerceIn(2200, 2700)
                } else {
                    (deskMax + 650).coerceIn(2350, 2700)
                }
            }
        }
        return c
    }

    companion object {
        fun classify(c: IntArray, padThresh: Int, lowContrastDesk: Boolean = false): PadReading {
            if (lowContrastDesk) {
                return PadReading(c, false, false, false, false, 0, padThresh, PadContact.LOW_CONTRAST_BLIND)
            }
            val la = c[0] > padThresh
            val lf = c[1] > padThresh
            val rf = c[2] > padThresh
            val ra = c[3] > padThresh
            val onCount = listOf(la, lf, rf, ra).count { it }

            val contact = when {
                onCount == 0 -> PadContact.ALL_OFF
                onCount == 4 -> PadContact.ALL_ON
                onCount == 3 -> PadContact.THREE_ON
                la && ra -> PadContact.BOTH_HEELS
                la && !ra -> PadContact.LEFT_ONLY
                ra && !la -> PadContact.RIGHT_ONLY
                else -> PadContact.FRONT_ONLY
            }
            return PadReading(c, la, lf, rf, ra, onCount, padThresh, contact)
        }
    }

    fun read(): PadReading {
        val c = mcu.readCliffAdc()
            ?: return PadReading(null, false, false, false, false, 0, padThresh, PadContact.UNKNOWN)

        if (lowContrastDesk) {
            return classify(c, padThresh, lowContrastDesk = true)
        }

        if (profile.padThreshOverride !in 1800..3200) {
            val maxNow = c.maxOrNull() ?: 0
            if (maxNow >= 3000) {
                // Adaptive threshold matching factory IsPile logic (max - 350)
                padThresh = (maxNow - 350).coerceIn(2350, 2700)
            }
        }

        return classify(c, padThresh, lowContrastDesk = false)
    }

    /**
     * Strict flat-desk invariant check for RECOVER:
     * returns true ONLY when all 4 optical channels are safely below the pad threshold.
     */
    fun isClearlyOffPad(r: PadReading): Boolean {
        if (lowContrastDesk) return true // On black mat/desk, rely on bounded forward steps + ToF
        val raw = r.raw ?: return false
        val clearCutoff = (padThresh - 250).coerceAtLeast(1900)
        return raw.all { it < clearCutoff }
    }
}
