package org.joergmlpts.podcasts.data.ai

/**
 * The inference surface the analyzer needs, so the real LiteRT model can be swapped for a fake in
 * tests. Implementations must be created, used and closed on one background thread.
 */
interface AudioModel : AutoCloseable {
    /** How many mono 16 kHz samples one analysis window holds. */
    val windowSamples: Int

    /** How many scores one window produces (one probability per audio class). */
    val scoresCount: Int

    /** Name of the accelerator in use, for logging. */
    val acceleratorName: String

    /** Runs one window of PCM in `[-1, 1]` and returns one probability per audio class. */
    fun infer(audioSamples: FloatArray): FloatArray
}
