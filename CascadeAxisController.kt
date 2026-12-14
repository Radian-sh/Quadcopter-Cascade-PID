package com.banumusateam.digitalpid

import kotlin.math.max
import kotlin.math.min

class DiscretePID(
    var kp: Double = 0.0,
    var ki: Double = 0.0,
    var kd: Double = 0.0,
    var minOutput: Double = -250.0,
    var maxOutput: Double = 250.0
) {
    var integral: Double = 0.0
        private set
    var prevError: Double = 0.0
        private set
    var currentError: Double = 0.0
        private set
    var currentOutput: Double = 0.0
        private set
    private var firstRun: Boolean = true

    fun setSaturationLimits(minVal: Double, maxVal: Double) {
        if (minVal <= maxVal) {
            minOutput = minVal
            maxOutput = maxVal
        } else {
            minOutput = maxVal
            maxOutput = minVal
        }
    }

    fun compute(setpoint: Double, measured: Double, dtSeconds: Double): Double {
        currentError = setpoint - measured

        if (firstRun) {
            prevError = currentError
            firstRun = false
        }

        val pTerm = kp * currentError

        // Integral with Anti-Windup clamped to [minOutput, maxOutput]
        integral += ki * currentError * dtSeconds
        integral = clamp(integral, minOutput, maxOutput)

        // Derivative term protected against zero/negative dt
        val dTerm = if (dtSeconds > 0.0) {
            kd * (currentError - prevError) / dtSeconds
        } else {
            0.0
        }

        val u = clamp(pTerm + integral + dTerm, minOutput, maxOutput)
        prevError = currentError
        currentOutput = u
        return u
    }

    fun reset() {
        integral = 0.0
        prevError = 0.0
        currentError = 0.0
        currentOutput = 0.0
        firstRun = true
    }

    private fun clamp(value: Double, minVal: Double, maxVal: Double): Double {
        return max(minVal, min(maxVal, value))
    }
}

/**
 * Represents one complete quadcopter axis (Roll, Pitch, or Yaw)
 * combining:
 *   1. Inner PID (Angle Control -> Desired Angular Rate)
 *   2. Tunable Butterworth Low-Pass Filter on Inner PID output
 *   3. Outer PID (Angular Rate -> Torque)
 */
class CascadeAxisController(val axisName: String) {
    val anglePID = DiscretePID(minOutput = -250.0, maxOutput = 250.0)
    val ratePID = DiscretePID(minOutput = -1000.0, maxOutput = 1000.0)

    var enableAngle: Boolean = false
    var enableRate: Boolean = false
    var linkedCascade: Boolean = true // Auto-feeds filtered AnglePIDOutput -> desiredRate

    var desiredAngle: Double = 0.0
    var manualDesiredRate: Double = 0.0

    var sampleTimeAngleMs: Long = 10L
    var sampleTimeRateMs: Long = 10L

    // Tunable Butterworth Low-Pass Filter parameters at Inner PID output
    var enableInnerFilter: Boolean = true
    var innerFilterOrder: Int = 2
        private set
    var innerFilterCutoffHz: Double = 15.0
        private set
    var filteredAnglePIDOutput: Double = 0.0
        private set

    private var innerOutputFilter: ButterworthLowPass? = null

    init {
        configureInnerOutputFilter(
            cutoffHz = innerFilterCutoffHz,
            order = innerFilterOrder,
            enabled = enableInnerFilter
        )
    }

    /**
     * Rebuilds the Butterworth low-pass filter using the current Inner PID sampling rate
     * (fs = 1000 / sampleTimeAngleMs). Clamps cutoff strictly inside (0, Nyquist) to prevent crashes.
     *
     * @return The actual clamped cutoff frequency (Hz) applied to the filter.
     */
    @Synchronized
    fun configureInnerOutputFilter(
        cutoffHz: Double,
        order: Int = innerFilterOrder,
        enabled: Boolean = enableInnerFilter
    ): Double {
        enableInnerFilter = enabled
        val safeOrder = order.coerceIn(1, 8)
        val sampleRateHz = 1000.0 / sampleTimeAngleMs.coerceAtLeast(1L).toDouble()
        val nyquistHz = sampleRateHz / 2.0

        val minValidCutoff = 0.05
        val maxValidCutoff = nyquistHz - 0.05

        if (maxValidCutoff <= minValidCutoff) {
            // Sampling period too slow for a valid digital filter; bypass safely
            innerFilterOrder = safeOrder
            innerFilterCutoffHz = 0.0
            innerOutputFilter = null
            enableInnerFilter = false
            return 0.0
        }

        val safeCutoff = cutoffHz.coerceIn(minValidCutoff, maxValidCutoff)
        innerFilterOrder = safeOrder
        innerFilterCutoffHz = safeCutoff

        innerOutputFilter = ButterworthLowPass(
            order = safeOrder,
            sampleRate = sampleRateHz,
            cutoffFreq = safeCutoff
        )
        return safeCutoff
    }

    @Synchronized
    fun stepAngle(measuredAngle: Double): Double {
        if (!enableAngle) {
            filteredAnglePIDOutput = 0.0
            return 0.0
        }
        val dt = sampleTimeAngleMs / 1000.0
        val rawRateCommand = anglePID.compute(desiredAngle, measuredAngle, dt)

        // Apply Butterworth Low-Pass Filter at the output of the Inner PID
        filteredAnglePIDOutput = if (enableInnerFilter) {
            innerOutputFilter?.process(rawRateCommand) ?: rawRateCommand
        } else {
            rawRateCommand
        }
        return filteredAnglePIDOutput
    }

    @Synchronized
    fun stepRate(measuredRate: Double): Double {
        if (!enableRate) return 0.0
        val dt = sampleTimeRateMs / 1000.0
        val activeRateSetpoint = if (enableAngle && linkedCascade) {
            filteredAnglePIDOutput
        } else {
            manualDesiredRate
        }
        return ratePID.compute(activeRateSetpoint, measuredRate, dt)
    }

    @Synchronized
    fun stopAngle() {
        enableAngle = false
        anglePID.reset()
        innerOutputFilter?.reset()
        filteredAnglePIDOutput = 0.0
    }

    @Synchronized
    fun stopRate() {
        enableRate = false
        ratePID.reset()
    }
}
