package org.joergmlpts.podcasts.data.ai

import android.content.Context
import android.util.Log
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.joergmlpts.podcasts.data.local.EpisodeDao
import org.joergmlpts.podcasts.data.local.EpisodeEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class EpisodeAudioAnalyzerTest {

    private val context: Context = mockk(relaxed = true)
    private val episodeDao: EpisodeDao = mockk(relaxed = true)
    private val labels = YamnetLabels.parse("""{"0": "Speech", "1": "Music"}""")

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.v(any(), any()) } returns 0
        every { Log.d(any(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any(), any()) } returns 0
        every { Log.e(any(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0

        tempDir = File(System.getProperty("java.io.tmpdir"), "audio_analysis_test_${System.currentTimeMillis()}")
        tempDir.mkdirs()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
        unmockkStatic(Log::class)
    }

    private fun downloadedEpisode(filePath: String): EpisodeEntity = EpisodeEntity(
        id = "ep-1",
        podcastId = "pod-1",
        title = "Episode one",
        description = "",
        pubDate = 1000L,
        audioUrl = "https://example.com/audio.mp3",
        duration = "10:00",
        durationSec = 600L,
        isDownloaded = true,
        localFilePath = filePath,
    )

    private fun streamingEpisode(durationSec: Long = 600L): EpisodeEntity = EpisodeEntity(
        id = "ep-2",
        podcastId = "pod-1",
        title = "Episode two",
        description = "",
        pubDate = 1000L,
        audioUrl = "https://example.com/audio.mp3",
        duration = "10:00",
        durationSec = durationSec,
    )

    private fun analyzer(source: AudioWindowSource, model: AudioModel): EpisodeAudioAnalyzer =
        EpisodeAudioAnalyzer(
            context = context,
            episodeDao = episodeDao,
            windowSource = source,
            labelsProvider = { labels },
            modelProvider = { model },
        )

    /**
     * Scores one window. The optional per-call functions let a run change second by second.
     * The fake labels are `{"0": "Speech", "1": "Music"}`, so index 0 is speech, 1 is music.
     */
    private class FakeModel(
        private val speechScore: Float = 0.9f,
        private val musicScore: Float = 0.05f,
        private val speechScoreForCall: ((Int) -> Float)? = null,
        private val musicScoreForCall: ((Int) -> Float)? = null,
        override val windowSamples: Int = 1560,
        /** Blocks inside [infer] so the classifier thread can be held while the decoder runs ahead. */
        private val inferDelayMs: Long = 0L,
    ) : AudioModel {
        override val scoresCount: Int = 2
        override val acceleratorName: String = "fake"

        // Written on the classifier thread, read from the test thread.
        @Volatile var inferCalls: Int = 0
        @Volatile var closed: Boolean = false

        override fun infer(audioSamples: FloatArray): FloatArray {
            if (inferDelayMs > 0) Thread.sleep(inferDelayMs)
            val speech = speechScoreForCall?.invoke(inferCalls) ?: speechScore
            val music = musicScoreForCall?.invoke(inferCalls) ?: musicScore
            inferCalls += 1
            return floatArrayOf(speech, music)
        }

        override fun close() {
            closed = true
        }
    }

    private class FakeWindowSource(
        private val windowCount: Int,
        private val error: Throwable? = null,
        private val progressValues: List<Int> = listOf(0, 50, 100),
    ) : AudioWindowSource {
        var audioUri: String? = null
        var windowSamples: Int = 0
        var strideSamples: Int = 0
        var range: SecondRange? = null
        var durationSec: Int = -1
        val windowLengths = mutableListOf<Int>()

        override fun forEachWindow(
            audioUri: String,
            windowSamples: Int,
            strideSamples: Int,
            range: SecondRange,
            durationSec: Int,
            onWindow: (FloatArray) -> Unit,
            onProgress: (Int) -> Unit,
            isCancelled: () -> Boolean,
        ): Int {
            this.audioUri = audioUri
            this.windowSamples = windowSamples
            this.strideSamples = strideSamples
            this.range = range
            this.durationSec = durationSec

            error?.let { throw it }

            progressValues.forEach { onProgress(it) }
            repeat(windowCount) {
                windowLengths.add(windowSamples)
                onWindow(FloatArray(windowSamples))
            }
            return windowCount
        }
    }

    /**
     * Emits windows one at a time, checking for cancellation before each one, so a test can watch a
     * decode that is genuinely in flight and see whether the analyzer asked it to stop.
     */
    private class PacedWindowSource(
        private val windowCount: Int,
        private val delayMs: Long,
    ) : AudioWindowSource {
        val emitted = AtomicInteger(0)
        val cancelledSeen = AtomicBoolean(false)

        override fun forEachWindow(
            audioUri: String,
            windowSamples: Int,
            strideSamples: Int,
            range: SecondRange,
            durationSec: Int,
            onWindow: (FloatArray) -> Unit,
            onProgress: (Int) -> Unit,
            isCancelled: () -> Boolean,
        ): Int {
            var emitted = 0
            while (emitted < windowCount) {
                if (isCancelled()) {
                    cancelledSeen.set(true)
                    return emitted
                }
                if (delayMs > 0) Thread.sleep(delayMs)
                try {
                    onWindow(FloatArray(windowSamples))
                } catch (e: CancellationException) {
                    // The analyzer gave up handing this window over.
                    cancelledSeen.set(true)
                    throw e
                }
                emitted += 1
                this.emitted.set(emitted)
            }
            return emitted
        }
    }

    /**
     * Waits in real time for [condition]. The analyzer runs on its own threads, so the virtual clock
     * of `runTest` cannot advance them.
     */
    private fun awaitUntil(condition: () -> Boolean, timeoutMs: Long = 5_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10L)
        }
        return false
    }

    @Test
    fun speechAudioSetsTheSpeechBitInEverySecond() = runTest {
        val file = File(tempDir, "speech.mp3").apply { writeText("dummy audio") }
        val stored = slot<ByteArray>()

        val outcome = analyzer(FakeWindowSource(windowCount = 8), FakeModel(speechScore = 0.9f, musicScore = 0.05f))
            .analyze(downloadedEpisode(file.absolutePath)) { }

        assertTrue(outcome is AnalysisOutcome.Success)
        val result = (outcome as AnalysisOutcome.Success).result
        assertEquals(8, result.secondsAnalyzed)
        // Two bytes: 0b01 for each of the eight seconds, earliest second in the lowest bits.
        assertTrue(result.segments.contentEquals(byteArrayOf(0b01010101.toByte(), 0b01010101.toByte())))

        coVerify { episodeDao.updateAudioSegments("ep-1", capture(stored)) }
        assertTrue(stored.captured.contentEquals(result.segments))
    }

    @Test
    fun musicAudioSetsTheMusicBitInEverySecond() = runTest {
        val file = File(tempDir, "music.mp3").apply { writeText("dummy audio") }

        val outcome = analyzer(FakeWindowSource(windowCount = 8), FakeModel(speechScore = 0.05f, musicScore = 0.9f))
            .analyze(downloadedEpisode(file.absolutePath)) { }

        val result = (outcome as AnalysisOutcome.Success).result
        assertTrue(result.segments.contentEquals(byteArrayOf(0b10101010.toByte(), 0b10101010.toByte())))

        val stored = slot<ByteArray>()
        coVerify { episodeDao.updateAudioSegments("ep-1", capture(stored)) }
        assertTrue(stored.captured.contentEquals(byteArrayOf(0b10101010.toByte(), 0b10101010.toByte())))
    }

    @Test
    fun speechAndMusicAudioSetsBothBits() = runTest {
        val file = File(tempDir, "both.mp3").apply { writeText("dummy audio") }

        val outcome = analyzer(FakeWindowSource(windowCount = 8), FakeModel(speechScore = 0.9f, musicScore = 0.8f))
            .analyze(downloadedEpisode(file.absolutePath)) { }

        val result = (outcome as AnalysisOutcome.Success).result
        assertTrue(result.segments.contentEquals(byteArrayOf(0b11111111.toByte(), 0b11111111.toByte())))
    }

    @Test
    fun eachWindowCodesTheSecondItStartsIn() = runTest {
        val file = File(tempDir, "mixed.mp3").apply { writeText("dummy audio") }
        val stored = slot<ByteArray>()

        // second 0 speech, 1 music, 2 both, 3 neither, 4 speech again
        val codes = listOf(SPEECH_BIT, MUSIC_BIT, SPEECH_BIT or MUSIC_BIT, 0, SPEECH_BIT)
        val model = FakeModel(
            speechScoreForCall = { call -> if (codes[call] and SPEECH_BIT != 0) 0.9f else 0.05f },
            musicScoreForCall = { call -> if (codes[call] and MUSIC_BIT != 0) 0.9f else 0.05f },
        )

        val outcome = analyzer(FakeWindowSource(windowCount = codes.size), model)
            .analyze(downloadedEpisode(file.absolutePath)) { }

        val result = (outcome as AnalysisOutcome.Success).result
        assertEquals(codes.size, result.secondsAnalyzed)
        assertTrue(
            result.segments.contentEquals(
                byteArrayOf(
                    (codes[0] or (codes[1] shl 2) or (codes[2] shl 4) or (codes[3] shl 6)).toByte(),
                    codes[4].toByte(),
                ),
            ),
        )

        coVerify { episodeDao.updateAudioSegments("ep-1", capture(stored)) }
        assertTrue(hasSpeech(stored.captured, 4))
        assertTrue(hasMusic(stored.captured, 2))
        assertFalse(hasSpeech(stored.captured, 3))
        assertFalse(hasMusic(stored.captured, 3))
    }

    @Test
    fun downloadedFileIsUsedInsteadOfTheUrl() = runTest {
        val file = File(tempDir, "offline.mp3").apply { writeText("dummy audio") }
        val source = FakeWindowSource(windowCount = 4)

        analyzer(source, FakeModel(0.9f, 0.05f)).analyze(downloadedEpisode(file.absolutePath)) { }

        assertEquals(file.absolutePath, source.audioUri)
    }

    @Test
    fun missingLocalFileFallsBackToTheUrl() = runTest {
        val source = FakeWindowSource(windowCount = 4)
        val episode = downloadedEpisode(File(tempDir, "gone.mp3").absolutePath)

        analyzer(source, FakeModel(0.9f, 0.05f)).analyze(episode) { }

        assertEquals("https://example.com/audio.mp3", source.audioUri)
    }

    @Test
    fun theEpisodeDurationIsForwardedToTheSource() = runTest {
        val file = File(tempDir, "duration.mp3").apply { writeText("dummy audio") }
        val source = FakeWindowSource(windowCount = 2)

        analyzer(source, FakeModel(0.9f, 0.05f)).analyze(downloadedEpisode(file.absolutePath)) { }

        // A remote pass maps seconds onto bytes with this figure, so the analyzer has to supply it.
        assertEquals(600, source.durationSec)
    }

    @Test
    fun windowsUseTheModelsWindowLengthAndTheAnalysisStride() = runTest {
        val file = File(tempDir, "stride.mp3").apply { writeText("dummy audio") }
        val source = FakeWindowSource(windowCount = 3)

        analyzer(source, FakeModel(0.9f, 0.05f, windowSamples = 1560))
            .analyze(downloadedEpisode(file.absolutePath)) { }

        assertEquals(1560, source.windowSamples)
        // A one-second stride means one inference per second of audio.
        assertEquals(TARGET_SAMPLE_RATE, source.strideSamples)
        assertEquals(ANALYSIS_STRIDE_MS * TARGET_SAMPLE_RATE / 1000L, source.strideSamples.toLong())
        assertEquals(listOf(1560, 1560, 1560), source.windowLengths)
    }

    @Test
    fun oneInferencePerWindow() = runTest {
        val file = File(tempDir, "inferences.mp3").apply { writeText("dummy audio") }
        val model = FakeModel(0.9f, 0.05f)

        analyzer(FakeWindowSource(windowCount = 6), model).analyze(downloadedEpisode(file.absolutePath)) { }

        assertEquals(6, model.inferCalls)
    }

    @Test
    fun progressIsForwardedToTheCaller() = runTest {
        val file = File(tempDir, "progress.mp3").apply { writeText("dummy audio") }
        val reported = mutableListOf<Int>()

        analyzer(FakeWindowSource(windowCount = 2), FakeModel(0.9f, 0.05f))
            .analyze(downloadedEpisode(file.absolutePath)) { reported.add(it) }

        assertEquals(listOf(0, 50, 100), reported)
    }

    @Test
    fun undecodableAudioFailsWithoutTouchingTheDatabase() = runTest {
        val file = File(tempDir, "bad.mp3").apply { writeText("dummy audio") }
        val source = FakeWindowSource(windowCount = 1, error = AudioDecodeException("No decoder for audio/x-weird"))

        val outcome = analyzer(source, FakeModel(0.9f, 0.05f)).analyze(downloadedEpisode(file.absolutePath)) { }

        assertTrue(outcome is AnalysisOutcome.Failed)
        assertEquals("No decoder for audio/x-weird", (outcome as AnalysisOutcome.Failed).message)
        coVerify(exactly = 0) { episodeDao.updateAudioSegments(any(), any()) }
    }

    @Test
    fun episodeWithoutAnyAudioFails() = runTest {
        val episode = EpisodeEntity(
            id = "ep-3",
            podcastId = "pod-1",
            title = "No audio",
            description = "",
            pubDate = 1000L,
            audioUrl = "",
            duration = "0:00",
            durationSec = 0L,
        )

        val outcome = analyzer(FakeWindowSource(windowCount = 1), FakeModel(0.9f, 0.05f)).analyze(episode) { }

        assertTrue(outcome is AnalysisOutcome.Failed)
        coVerify(exactly = 0) { episodeDao.updateAudioSegments(any(), any()) }
    }

    @Test
    fun zeroWindowsFailsInsteadOfStoringAnEmptyResult() = runTest {
        val file = File(tempDir, "empty.mp3").apply { writeText("dummy audio") }

        val outcome = analyzer(FakeWindowSource(windowCount = 0), FakeModel(0.9f, 0.05f))
            .analyze(downloadedEpisode(file.absolutePath)) { }

        assertTrue(outcome is AnalysisOutcome.Failed)
        assertEquals("No audio could be analysed", (outcome as AnalysisOutcome.Failed).message)
        coVerify(exactly = 0) { episodeDao.updateAudioSegments(any(), any()) }
    }

    @Test
    fun streamingEpisodeIsAnalysedFromItsUrl() = runTest {
        val source = FakeWindowSource(windowCount = 5)

        val outcome = analyzer(source, FakeModel(0.9f, 0.05f)).analyze(streamingEpisode()) { }

        assertTrue(outcome is AnalysisOutcome.Success)
        assertEquals("https://example.com/audio.mp3", source.audioUri)
    }

    /** Cancelling mid-decode must stop the decoding thread, cancel the caller, and store nothing. */
    @Test
    fun cancellingAnAnalysisStopsTheDecodeAndStoresNothing() = runTest {
        val file = File(tempDir, "cancel.mp3").apply { writeText("dummy audio") }
        val source = PacedWindowSource(windowCount = 1_000, delayMs = 10L)
        val model = FakeModel(0.9f, 0.05f)
        val instance = analyzer(source, model)

        // Run the analysis on a real dispatcher: the analyzer's threads are real ones, and a
        // coroutine launched on the test dispatcher would only start once this body yields.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cancelled = CompletableDeferred<CancellationException>()
        scope.launch {
            try {
                instance.analyze(downloadedEpisode(file.absolutePath)) { }
                cancelled.completeExceptionally(AssertionError("analyze should have been cancelled"))
            } catch (e: CancellationException) {
                cancelled.complete(e)
            }
        }

        assertTrue("the pipeline never started", awaitUntil(condition = { model.inferCalls >= 2 }))

        instance.cancelAnalysis("ep-1")

        cancelled.await()
        // The decode thread notices the cancellation on its next pass, so wait for it.
        assertTrue("the decode never saw the cancellation", awaitUntil(condition = { source.cancelledSeen.get() }))
        assertTrue("the decode ran to the end", source.emitted.get() < 1_000)
        coVerify(exactly = 0) { episodeDao.updateAudioSegments(any(), any()) }
        scope.cancel()
        instance.close()
        // The model is closed on the analyzer's own thread, which may still be finishing a window.
        assertTrue("the model was never closed", awaitUntil(condition = { model.closed }))
    }

    /**
     * Cancelling while the classifier is busy and the window queue is full must not leave either
     * thread blocked on the other: the decoder gives up handover and the caller is cancelled.
     */
    @Test
    fun cancellingWhileTheQueueIsFullStopsBothThreads() = runTest {
        val file = File(tempDir, "cancel-full.mp3").apply { writeText("dummy audio") }
        // No decode delay: the producer runs ahead until the queue of pooled buffers is exhausted.
        val source = PacedWindowSource(windowCount = 1_000, delayMs = 0L)
        val model = FakeModel(0.9f, 0.05f, inferDelayMs = 150L)
        val instance = analyzer(source, model)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cancelled = CompletableDeferred<CancellationException>()
        scope.launch {
            try {
                instance.analyze(downloadedEpisode(file.absolutePath)) { }
                cancelled.completeExceptionally(AssertionError("analyze should have been cancelled"))
            } catch (e: CancellationException) {
                cancelled.complete(e)
            }
        }

        assertTrue("the classifier never ran", awaitUntil(condition = { model.inferCalls >= 1 }))
        assertTrue("the decoder never ran ahead", awaitUntil(condition = { source.emitted.get() >= 3 }))

        instance.cancelAnalysis("ep-1")

        cancelled.await()
        // The producer is blocked handing a window over; it must give up rather than stay blocked.
        assertTrue(
            "the decoder stayed blocked on a full queue",
            awaitUntil(condition = { source.cancelledSeen.get() }, timeoutMs = 2_000L),
        )
        assertTrue("the decode ran to the end", source.emitted.get() < 1_000)
        coVerify(exactly = 0) { episodeDao.updateAudioSegments(any(), any()) }
        scope.cancel()
        instance.close()
        // The model is closed on the analyzer's own thread, which may still be finishing a window.
        assertTrue("the model was never closed", awaitUntil(condition = { model.closed }))
    }

    /**
     * Records every range it is asked to decode, so a test can see the order the while-playing
     * analysis covers an episode in. Windows are emitted per pass, which is what the analyzer labels
     * against `range.startSecond`.
     */
    private class RangeRecordingWindowSource(
        private val windowsPerPass: Int,
        private val delayMs: Long = 0L,
    ) : AudioWindowSource {
        val ranges = java.util.concurrent.CopyOnWriteArrayList<SecondRange>()
        val emitted = AtomicInteger(0)
        val cancelledSeen = AtomicBoolean(false)

        override fun forEachWindow(
            audioUri: String,
            windowSamples: Int,
            strideSamples: Int,
            range: SecondRange,
            durationSec: Int,
            onWindow: (FloatArray) -> Unit,
            onProgress: (Int) -> Unit,
            isCancelled: () -> Boolean,
        ): Int {
            ranges.add(range)
            var emittedForPass = 0
            while (emittedForPass < windowsPerPass) {
                if (isCancelled()) {
                    cancelledSeen.set(true)
                    return emittedForPass
                }
                if (delayMs > 0) Thread.sleep(delayMs)
                try {
                    onWindow(FloatArray(windowSamples))
                } catch (e: CancellationException) {
                    cancelledSeen.set(true)
                    throw e
                }
                emittedForPass += 1
                emitted.set(emitted.get() + 1)
            }
            return emittedForPass
        }
    }

    @Test
    fun whilePlayingDecodesTheWindowAroundThePlayheadFirst() = runTest {
        val file = File(tempDir, "live.mp3").apply { writeText("dummy audio") }
        val source = RangeRecordingWindowSource(windowsPerPass = 2)

        val job = analyzer(source, FakeModel(0.9f, 0.05f))
            .analyzeWhilePlaying(downloadedEpisode(file.absolutePath), currentPositionSec = { 600 }) { _, _ -> }
        assertTrue("the live run never finished", awaitUntil(condition = { job?.isCompleted == true }))

        // The audio is on disk, so the window around the playhead goes first and the rest of the 600 s
        // episode follows: there is no transfer cost to ration.
        assertEquals(
            listOf(
                SecondRange(300, 600),
                SecondRange(0, 300),
            ),
            source.ranges.toList(),
        )
    }

    @Test
    fun whilePlayingStaysNearThePlayheadWhenTheAudioIsStreamed() = runTest {
        val source = RangeRecordingWindowSource(windowsPerPass = 2)
        val instance = analyzer(source, FakeModel(0.9f, 0.05f))

        // 80 minutes of audio, streamed: the run promises one window at a time ahead of a listener parked
        // at second 100, and stops there rather than fetching the remaining 78 minutes.
        instance.analyzeWhilePlaying(
            streamingEpisode(durationSec = 4_815L),
            currentPositionSec = { 100 },
        ) { _, _ -> }
        assertTrue("the first two passes never ran", awaitUntil(condition = { source.ranges.size >= 2 }))

        assertEquals(
            listOf(SecondRange(0, 400), SecondRange(400, 1_000)),
            source.ranges.take(2),
        )
        // The listener is parked at second 100, so there is nothing more worth classifying: give the
        // run time to prove it waits rather than running ahead of the user.
        Thread.sleep(2_000L)
        assertEquals(2, source.ranges.size)

        // Stopping playback while it waits must release the run. No decode is in flight, so there is
        // nothing for the source to notice - the job itself is what has to go away.
        instance.cancelAnalysis("ep-2")
        assertTrue("the waiting run never ended", awaitUntil(condition = { !instance.isAnalysing("ep-2") }))
        coVerify(exactly = 0) { episodeDao.updateAudioSegments(any(), any()) }
        instance.close()
    }

    @Test
    fun whilePlayingCodesTheSecondOfTheEpisodeNotTheSecondOfThePass() = runTest {
        val file = File(tempDir, "absolute.mp3").apply { writeText("dummy audio") }
        val source = RangeRecordingWindowSource(windowsPerPass = 2)
        val stored = slot<ByteArray>()

        val job = analyzer(source, FakeModel(speechScore = 0.9f, musicScore = 0.05f))
            .analyzeWhilePlaying(downloadedEpisode(file.absolutePath), currentPositionSec = { 600 }) { _, _ -> }
        assertTrue("the live run never finished", awaitUntil(condition = { job?.isCompleted == true }))

        coVerify { episodeDao.updateAudioSegments("ep-1", capture(stored)) }
        // The passes classified seconds 300-301 and 0-1, and nothing between them.
        assertTrue(hasSpeech(stored.captured, 300))
        assertTrue(hasSpeech(stored.captured, 301))
        assertTrue(hasSpeech(stored.captured, 1))
        assertFalse(hasSpeech(stored.captured, 2))
        // The bitmap is padded up to the furthest classified second.
        assertEquals(76, stored.captured.size)
    }

    @Test
    fun whilePlayingPublishesTheBitmapAsItWorks() = runTest {
        val file = File(tempDir, "publish.mp3").apply { writeText("dummy audio") }
        val source = RangeRecordingWindowSource(windowsPerPass = 20)
        val published = java.util.concurrent.CopyOnWriteArrayList<List<SecondRange>>()

        val job = analyzer(source, FakeModel(0.9f, 0.05f))
            .analyzeWhilePlaying(downloadedEpisode(file.absolutePath), currentPositionSec = { 600 }) { _, covered ->
                published.add(covered.toList())
            }
        assertTrue("the live run never finished", awaitUntil(condition = { job?.isCompleted == true }))

        // One publish every LIVE_ANALYSIS_PUBLISH_EVERY_SEC seconds of work, plus a final one.
        assertEquals(3, published.size)
        assertEquals(listOf(SecondRange(300, 315)), published[0].toList())
        assertEquals(
            listOf(SecondRange(300, 600), SecondRange(0, 15)),
            published[1].toList(),
        )
        assertEquals(
            listOf(SecondRange(300, 600), SecondRange(0, 300)),
            published[2].toList(),
        )
    }

    @Test
    fun whilePlayingIsANoOpWhileTheEpisodeIsAlreadyBeingAnalysed() = runTest {
        val file = File(tempDir, "twice.mp3").apply { writeText("dummy audio") }
        val instance = analyzer(PacedWindowSource(windowCount = 1_000, delayMs = 10L), FakeModel(0.9f, 0.05f))

        val first = instance.analyzeWhilePlaying(downloadedEpisode(file.absolutePath), currentPositionSec = { 600 }) { _, _ -> }
        assertTrue("the first live run never started", awaitUntil(condition = { first != null }))
        assertTrue("no decode is in flight", awaitUntil(condition = { instance.isAnalysing("ep-1") }))

        val second = instance.analyzeWhilePlaying(downloadedEpisode(file.absolutePath), currentPositionSec = { 600 }) { _, _ -> }
        assertTrue("the episode was analysed twice", second == null)

        instance.cancelAnalysis("ep-1")
        assertTrue("the run was never deregistered", awaitUntil(condition = { !instance.isAnalysing("ep-1") }))
        instance.close()
    }

    @Test
    fun stoppingALiveRunStoresNothing() = runTest {
        val file = File(tempDir, "stop.mp3").apply { writeText("dummy audio") }
        val source = PacedWindowSource(windowCount = 1_000, delayMs = 10L)
        val instance = analyzer(source, FakeModel(0.9f, 0.05f))

        instance.analyzeWhilePlaying(downloadedEpisode(file.absolutePath), currentPositionSec = { 600 }) { _, _ -> }
        assertTrue("the live decode never started", awaitUntil(condition = { source.emitted.get() >= 2 }))

        instance.cancelAnalysis("ep-1")
        assertTrue("the decode never noticed the stop", awaitUntil(condition = { source.cancelledSeen.get() }))

        // A half-classified episode must not look finished on the episode row.
        coVerify(exactly = 0) { episodeDao.updateAudioSegments(any(), any()) }
        instance.close()
    }
}
