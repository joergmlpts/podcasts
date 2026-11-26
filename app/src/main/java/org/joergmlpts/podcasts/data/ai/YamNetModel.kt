package org.joergmlpts.podcasts.data.ai

import android.content.Context
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.io.File

const val YAMNET_MODEL_ASSET = "yamnet.tflite"

/**
 * Bump when the bundled model changes; the staged file and the XNNPACK weight cache are versioned,
 * so an old staged copy is replaced instead of reused.
 */
private const val MODEL_VERSION = "v3"

/**
 * Only used if the model's input buffer size cannot be read back. The bundled classification export
 * takes one static window of 15600 mono 16 kHz samples (~0.975 s).
 */
private const val FALLBACK_WINDOW_SAMPLES = 15_600

/**
 * YAMNet audio event classifier running through LiteRT's `CompiledModel` API.
 *
 * The bundled export is YAMNet's classification graph: one static input window of audio samples and
 * one static `[1, 521]` score output. The other YAMNet export has dynamic-sized tensors, which LiteRT's
 * delegates cannot compile/run, so sizes are read from the model rather than assumed.
 *
 * Must be created, run and closed on one background thread (see [EpisodeAudioAnalyzer]). Input tensors
 * and output tensors are allocated once and reused.
 */
class YamNetModel private constructor(
    private val model: CompiledModel,
    private val inputs: List<TensorBuffer>,
    private val outputs: List<TensorBuffer>,
    private val accelerator: Accelerator,
    private val scoresIndex: Int,
    override val scoresCount: Int,
) : AudioModel {
    private var closed = false

    override val windowSamples: Int = readInputElementCount(inputs[0])
    override val acceleratorName: String get() = accelerator.name

    /** Runs one analysis window of mono 16 kHz PCM in `[-1, 1]` and returns one score per class. */
    override fun infer(audioSamples: FloatArray): FloatArray {
        val window = FloatArray(windowSamples)
        val copyLength = minOf(audioSamples.size, windowSamples)
        for (index in 0 until copyLength) {
            window[index] = audioSamples[index]
        }
        inputs[0].writeFloat(window)
        model.run(inputs, outputs)
        return outputs[scoresIndex].readFloat()
    }

    override fun close() {
        if (closed) return
        closed = true
        (inputs + outputs).forEach { buffer -> runCatching { buffer.close() } }
        runCatching { model.close() }
    }

    companion object {
        /**
         * Loads the bundled model. Throws `LiteRtException` when the requested accelerator cannot run
         * the model; callers are expected to retry on [Accelerator.CPU].
         */
        fun create(
            context: Context,
            accelerator: Accelerator,
            environment: Environment,
            scoresCount: Int,
            assetName: String = YAMNET_MODEL_ASSET,
        ): YamNetModel {
            val stagedFile = stageModelAsset(context, assetName)
            val options = cpuOptions(context, accelerator)

            val model = CompiledModel.create(stagedFile.absolutePath, options, environment)
            val inputs = mutableListOf<TensorBuffer>()
            val outputs = mutableListOf<TensorBuffer>()

            try {
                inputs += model.createInputBuffers()
                outputs += model.createOutputBuffers()

                val scoresIndex = outputs.indexOfFirst { buffer -> buffer.readFloat().size == scoresCount }
                if (scoresIndex < 0) {
                    throw IllegalStateException("Model has no score output of $scoresCount elements")
                }

                val instance = YamNetModel(
                    model = model,
                    inputs = inputs,
                    outputs = outputs,
                    accelerator = accelerator,
                    scoresIndex = scoresIndex,
                    scoresCount = scoresCount,
                )
                instance.infer(FloatArray(instance.windowSamples)) // warm-up run
                return instance
            } catch (e: Exception) {
                (inputs + outputs).forEach { buffer -> runCatching { buffer.close() } }
                runCatching { model.close() }
                throw e
            }
        }

        /**
         * Copies the asset into `noBackupFilesDir` once so LiteRT can map the file instead of keeping
         * another copy of its bytes in the native heap. The staged filename is versioned, and the
         * previous version's file is deleted.
         */
        private fun stageModelAsset(context: Context, assetName: String): File {
            val file = File(context.noBackupFilesDir, "$MODEL_VERSION-$assetName")
            if (!file.isFile) {
                context.noBackupFilesDir.listFiles()?.forEach { existing ->
                    if (existing.name.endsWith("-$assetName")) existing.delete()
                }
                val temporary = File("${file.path}.tmp")
                context.assets.open(assetName).use { input ->
                    temporary.outputStream().use { output -> input.copyTo(output) }
                }
                check(temporary.renameTo(file)) { "Could not stage $assetName" }
            }
            return file
        }

        /**
         * Options tuned for memory: a versioned XNNPACK weight cache keeps packed weights off the
         * heap on later loads, and the transient indirection flag replaces per-operator pointer tables.
         */
        private fun cpuOptions(context: Context, accelerator: Accelerator): CompiledModel.Options {
            val options = if (accelerator == Accelerator.GPU) {
                CompiledModel.Options(Accelerator.GPU, Accelerator.CPU)
            } else {
                CompiledModel.Options(Accelerator.CPU)
            }

            val prefix = "$YAMNET_MODEL_ASSET-"
            val weightCache = File(context.codeCacheDir, "$prefix$MODEL_VERSION.xnnpack_cache")
            context.codeCacheDir.listFiles()?.forEach { existing ->
                if ((existing.name.startsWith(prefix) && existing.name.endsWith(".xnnpack_cache")) &&
                    (existing != weightCache)
                ) {
                    existing.delete()
                }
            }

            options.cpuOptions = CompiledModel.CpuOptions(
                numThreads = 4,
                // Default 0x3 plus the transient indirection flag 0x20.
                xnnPackFlags = 0x23,
                xnnPackWeightCachePath = weightCache.path,
            )
            return options
        }

        private fun readInputElementCount(buffer: TensorBuffer): Int {
            val size = runCatching { buffer.readFloat().size }.getOrDefault(FALLBACK_WINDOW_SAMPLES)
            return if (size > 0) size else FALLBACK_WINDOW_SAMPLES
        }
    }
}
