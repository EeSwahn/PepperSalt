package com.example.music.core

import org.jtransforms.fft.FloatFFT_1D
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

class AudioProcessor(val nFft: Int, val hopLength: Int) {

    private val window: FloatArray
    private val fft: FloatFFT_1D

    init {
        // Hann Window
        window = FloatArray(nFft) { i ->
            (0.5 * (1 - cos(2 * PI * i / nFft))).toFloat()
        }
        fft = FloatFFT_1D(nFft.toLong())
    }

    // Expose window for external overlap-add handling if needed
    fun getWindow(): FloatArray = window

    // Perform STFT on a single frame
    // Input: frameSamples (size should be nFft)
    // Returns: Complex Frame [Real, Imag, Real, Imag...] (size nFft * 2)
    fun stftFrame(frameSamples: FloatArray): FloatArray {
        val frame = FloatArray(nFft * 2)
        for (j in 0 until nFft) {
            if (j < frameSamples.size) {
                frame[2 * j] = frameSamples[j] * window[j]
                frame[2 * j + 1] = 0f
            }
        }
        fft.complexForward(frame)
        return frame
    }

    // Perform ISTFT on a single frame
    // Input: Complex Frame [Real, Imag...]
    // Returns: PCM Frame [Real...] (size nFft) - Windowed
    fun istftFrame(complexFrame: FloatArray): FloatArray {
        val frame = complexFrame.clone()
        fft.complexInverse(frame, true) // scaled
        
        val output = FloatArray(nFft)
        for (j in 0 until nFft) {
            output[j] = frame[2 * j] * window[j] // Apply window again for WOLA
        }
        return output
    }
}
