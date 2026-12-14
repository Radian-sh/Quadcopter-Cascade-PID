package com.banumusateam.digitalpid

import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.tan

/**
 * Reusable digital low-pass Butterworth IIR filter of arbitrary order.
 *
 * Designed from the normalized analog Butterworth prototype by factoring the
 * transfer function into cascaded 2nd-order sections (biquads)—plus a single
 * 1st-order section for odd orders—and discretizing via the bilinear transform
 * with frequency pre-warping.
 *
 * @property order      Filter order (N >= 1). Higher orders give steeper roll-off
 *                      (-20 * N dB/decade) at the cost of increased phase delay.
 * @property sampleRate Sampling frequency in Hz (fs).
 * @property cutoffFreq -3 dB cutoff frequency in Hz (0 < fc < fs / 2).
 * @throws IllegalArgumentException if [order] < 1 or [cutoffFreq] is outside (0, Nyquist).
 */
class ButterworthLowPass(
    val order: Int,
    val sampleRate: Double,
    val cutoffFreq: Double
) {

    /**
     * Single 2nd-order IIR section (biquad) implementing:
     *   H(z) = (b0 + b1*z^-1 + b2*z^-2) / (1 + a1*z^-1 + a2*z^-2)
     *
     * Uses Direct Form II Transposed for minimal state memory and improved
     * floating-point accuracy. Represents a 1st-order section when b2 = a2 = 0.
     */
    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double
    ) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        fun reset() {
            z1 = 0.0
            z2 = 0.0
        }
    }

    private val sections: List<Biquad>

    init {
        require(order >= 1) { "Filter order must be at least 1." }
        require(cutoffFreq > 0.0 && cutoffFreq < sampleRate / 2.0) {
            "Cutoff must be between 0 and Nyquist (sampleRate / 2)."
        }

        // Pre-warp cutoff frequency for the bilinear transform: K = tan(pi * fc / fs)
        val k = tan(PI * cutoffFreq / sampleRate)
        val k2 = k * k
        val list = mutableListOf<Biquad>()

        // 1. Cascaded 2nd-order sections from complex-conjugate pole pairs
        for (i in 0 until order / 2) {
            val c = 2.0 * sin((2 * i + 1) * PI / (2.0 * order))
            val a0 = 1.0 + c * k + k2

            list.add(
                Biquad(
                    b0 = k2 / a0,
                    b1 = (2.0 * k2) / a0,
                    b2 = k2 / a0,
                    a1 = 2.0 * (k2 - 1.0) / a0,
                    a2 = (1.0 - c * k + k2) / a0
                )
            )
        }

        // 2. Single 1st-order section for odd filter orders (real pole at s = -1)
        if (order % 2 == 1) {
            val a0 = 1.0 + k
            list.add(
                Biquad(
                    b0 = k / a0,
                    b1 = k / a0,
                    b2 = 0.0,
                    a1 = (k - 1.0) / a0,
                    a2 = 0.0
                )
            )
        }

        sections = list
    }

    /**
     * Filters a single incoming sample (ideal for real-time sensor or control loops).
     */
    fun process(sample: Double): Double {
        var y = sample
        for (section in sections) {
            y = section.process(y)
        }
        return y
    }

    /**
     * Filters an entire array of samples and returns a new filtered [DoubleArray].
     */
    fun process(samples: DoubleArray): DoubleArray {
        return DoubleArray(samples.size) { i -> process(samples[i]) }
    }

    /**
     * Filters an array in place to avoid extra memory allocation in tight loops.
     */
    fun processInPlace(samples: DoubleArray) {
        for (i in samples.indices) {
            samples[i] = process(samples[i])
        }
    }

    /**
     * Clears internal delay states. Call before reusing this instance on a new signal.
     */
    fun reset() {
        for (section in sections) {
            section.reset()
        }
    }
}
