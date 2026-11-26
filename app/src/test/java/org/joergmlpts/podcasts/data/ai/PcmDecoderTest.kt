package org.joergmlpts.podcasts.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PcmDecoderTest {

    private fun interleavedPcm(samplesPerChannel: Int, channelCount: Int): ByteBuffer {
        val buffer = ByteBuffer
            .allocate(samplesPerChannel * channelCount * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
        repeat(samplesPerChannel * channelCount) {
            buffer.putShort(16_384.toShort())
        }
        buffer.rewind()
        return buffer
    }

    @Test
    fun resamplerDownsamples44100To16000() {
        val resampler = InterleavedMonoResampler(44_100)
        val input = ShortArray(44_100) { 16_384 } // half full scale, i.e. 0.5

        val written = resampler.process(input, input.size, channelCount = 1)

        assertEquals(16_000, written)
        assertEquals(0.5f, resampler.output[0], 0.001f)
        assertEquals(0.5f, resampler.output[written - 1], 0.001f)
    }

    @Test
    fun resamplerInterpolatesBetweenSamples() {
        val resampler = InterleavedMonoResampler(32_000) // exactly 2x downsample
        val input = ShortArray(32_000) { index -> if (index % 2 == 0) 0 else 16_384 }

        val written = resampler.process(input, input.size, channelCount = 1)

        assertEquals(16_000, written)
        // Output sample j reads input position 2j, which is the even (0) sample.
        assertEquals(0f, resampler.output[0], 0.001f)
        assertEquals(0f, resampler.output[1], 0.001f)
    }

    /**
     * A linear ramp is the exact test for interpolation: resampling it must reproduce the same line,
     * except where the interpolation would run past the last frame, which is clamped.
     */
    @Test
    fun resamplerReproducesALinearRampExactly() {
        val resampler = InterleavedMonoResampler(24_000) // step = 1.5 input frames per output sample
        val frames = 32
        val input = ShortArray(frames) { index -> (index * 1_000).toShort() }

        val written = resampler.process(input, frames, channelCount = 1)

        assertEquals(22, written)
        for (j in 0 until written) {
            val position = 1.5 * j
            val index = position.toInt()
            val fraction = (position - index).toFloat()
            val left = index * 1_000
            val right = if (index + 1 < frames) (index + 1) * 1_000 else (frames - 1) * 1_000
            val expected = (left + (right - left) * fraction) / 32_768.0
            assertEquals(expected.toFloat(), resampler.output[j], 0.001f)
        }
        // The final sample sits at position 31.5 and is clamped to the last frame, not extrapolated.
        assertEquals(31_000 / 32_768.0f, resampler.output[written - 1], 0.001f)
    }

    @Test
    fun resamplerDownmixesStereoFrames() {
        val resampler = InterleavedMonoResampler(16_000)
        // Left at +0.5, right at -0.5: the mono average is silence.
        val input = ShortArray(4 * 2)
        for (frame in 0 until 4) {
            input[frame * 2] = 16_384
            input[frame * 2 + 1] = -16_384
        }

        val written = resampler.process(input, 4, channelCount = 2)

        assertEquals(4, written)
        repeat(written) { assertEquals(0f, resampler.output[it], 0.001f) }
    }

    @Test
    fun resamplerContinuesAcrossChunksWithoutRepeatingSamples() {
        val resampler = InterleavedMonoResampler(44_100)
        val chunk = ShortArray(1_000) { 16_384 }

        val first = resampler.process(chunk, chunk.size, channelCount = 1)
        val second = resampler.process(chunk, chunk.size, channelCount = 1)

        // Total outputs must match the total input time, not exceed it.
        assertTrue(first < 1_000)
        assertTrue(second < 1_000)
        assertTrue(first + second <= 2_000)
    }

    @Test
    fun pipelineDownmixesStereoAndEmitsWindows() {
        val windowSamples = 160
        val strideSamples = 320
        val pipeline = PcmPipeline(
            windowSamples = windowSamples,
            strideSamples = strideSamples,
            initialChannelCount = 2,
            sampleRate = 16_000,
        )

        val windows = mutableListOf<FloatArray>()
        // 640 frames at 16 kHz = 10.24 ms of audio per buffer; plenty for several windows.
        repeat(4) {
            pipeline.accept(interleavedPcm(samplesPerChannel = 640, channelCount = 2), 640 * 2 * 2) {
                windows.add(it.copyOf())
            }
        }
        pipeline.flush { windows.add(it.copyOf()) }

        assertTrue(windows.isNotEmpty())
        windows.forEach { window ->
            assertEquals(windowSamples, window.size)
            // Stereo average of 0.5 (two channels at 0.5 each) stays 0.5.
            assertEquals(0.5f, window[0], 0.01f)
        }
    }

    @Test
    fun windowsAreSpacedByTheStrideNotByTheWindowLength() {
        val windowSamples = 100
        val strideSamples = 400
        val pipeline = PcmPipeline(
            windowSamples = windowSamples,
            strideSamples = strideSamples,
            initialChannelCount = 1,
            sampleRate = 16_000,
        )

        val windowCount = mutableListOf<Int>()
        repeat(8) {
            pipeline.accept(interleavedPcm(samplesPerChannel = 100, channelCount = 1), 100 * 2) {
                windowCount.add(1)
            }
        }
        pipeline.flush { windowCount.add(1) }

        // 800 input samples at stride 400 -> windows at 0 and 400, plus possibly a tail.
        assertTrue(windowCount.size <= 3)
        assertTrue(windowCount.isNotEmpty())
    }

    @Test
    fun pipelineHandlesMidStreamFormatChanges() {
        val pipeline = PcmPipeline(
            windowSamples = 160,
            strideSamples = 320,
            initialChannelCount = 2,
            sampleRate = 44_100,
        )
        val windows = mutableListOf<FloatArray>()

        pipeline.accept(interleavedPcm(samplesPerChannel = 400, channelCount = 2), 400 * 2 * 2) {
            windows.add(it.copyOf())
        }
        pipeline.reconfigure(channelCount = 1, sampleRate = 16_000)
        repeat(6) {
            pipeline.accept(interleavedPcm(samplesPerChannel = 320, channelCount = 1), 320 * 2) {
                windows.add(it.copyOf())
            }
        }
        pipeline.flush { windows.add(it.copyOf()) }

        assertTrue(windows.isNotEmpty())
        windows.forEach { assertEquals(160, it.size) }
    }

    @Test
    fun emptyBufferProducesNoWindows() {
        val pipeline = PcmPipeline(
            windowSamples = 160,
            strideSamples = 320,
            initialChannelCount = 1,
            sampleRate = 16_000,
        )
        val windows = mutableListOf<FloatArray>()

        pipeline.accept(interleavedPcm(samplesPerChannel = 1, channelCount = 1), 0) { windows.add(it) }
        pipeline.flush { windows.add(it) }

        assertTrue(windows.isEmpty())
    }
}
