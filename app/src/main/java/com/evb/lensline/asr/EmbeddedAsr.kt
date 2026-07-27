package com.evb.lensline.asr

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class EmbeddedAsr(context: Context) : Closeable {
    private val recognizer: OnlineRecognizer
    private val sessionActive = AtomicBoolean(false)

    init {
        val modelConfig = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                encoder = "asr/encoder.int8.onnx",
                decoder = "asr/decoder.onnx",
                joiner = "asr/joiner.int8.onnx",
            ),
            tokens = "asr/tokens.txt",
            numThreads = 2,
            debug = false,
            provider = "cpu",
        )
        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = MODEL_SAMPLE_RATE, featureDim = 80),
            modelConfig = modelConfig,
            endpointConfig = EndpointConfig(),
            enableEndpoint = true,
            decodingMethod = "greedy_search",
            maxActivePaths = 4,
        )
        recognizer = OnlineRecognizer(
            assetManager = context.assets,
            config = config,
        )
        Log.i(TAG, "Offline streaming ASR initialized")
    }

    fun createSession(onHypothesis: (text: String, isFinal: Boolean) -> Unit): Session {
        check(sessionActive.compareAndSet(false, true)) { "Only one ASR session may run at a time" }
        return Session(onHypothesis)
    }

    override fun close() {
        recognizer.release()
    }

    inner class Session internal constructor(
        private val onHypothesis: (text: String, isFinal: Boolean) -> Unit,
    ) : Closeable {
        private val queue = ArrayBlockingQueue<QueueItem>(MAX_QUEUED_CHUNKS)
        private val closed = AtomicBoolean(false)
        private var recognitionGain = 1f
        private val worker = thread(
            start = true,
            isDaemon = true,
            name = "Lensline-ASR",
        ) {
            recognize()
        }

        fun offer(samples: ShortArray, count: Int, sampleRate: Int) {
            if (closed.get() || count <= 0) return
            val modelSamples = resampleForModel(samples, count, sampleRate)
            if (!queue.offer(QueueItem.Audio(modelSamples))) {
                queue.poll()
                queue.offer(QueueItem.Audio(modelSamples))
                Log.w(TAG, "ASR lagged; dropped one recognition-only PCM chunk")
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            while (!queue.offer(QueueItem.End)) {
                queue.poll()
            }
            worker.join(ASR_JOIN_TIMEOUT_MS)
            if (worker.isAlive) {
                worker.interrupt()
                Log.w(TAG, "ASR worker did not finish before timeout")
            }
        }

        private fun recognize() {
            val stream = recognizer.createStream()
            var lastPartial = ""
            try {
                Log.i(TAG, "ASR session started at $MODEL_SAMPLE_RATE Hz")
                while (!Thread.currentThread().isInterrupted) {
                    when (val item = queue.take()) {
                        is QueueItem.Audio -> {
                            val floats = FloatArray(item.samples.size) {
                                item.samples[it] / 32768f
                            }
                            stream.acceptWaveform(floats, sampleRate = MODEL_SAMPLE_RATE)
                            while (recognizer.isReady(stream)) {
                                recognizer.decode(stream)
                            }

                            val result = recognizer.getResult(stream).text.trim()
                            val endpoint = recognizer.isEndpoint(stream)
                            if (result.isNotEmpty() && result != lastPartial) {
                                onHypothesis(result, endpoint)
                                lastPartial = result
                            }
                            if (endpoint) {
                                recognizer.reset(stream)
                                lastPartial = ""
                            }
                        }

                        QueueItem.End -> {
                            stream.acceptWaveform(
                                FloatArray((MODEL_SAMPLE_RATE * 0.6).toInt()),
                                sampleRate = MODEL_SAMPLE_RATE,
                            )
                            stream.inputFinished()
                            while (recognizer.isReady(stream)) {
                                recognizer.decode(stream)
                            }
                            val finalText = recognizer.getResult(stream).text.trim()
                            if (finalText.isNotEmpty()) {
                                onHypothesis(finalText, true)
                            }
                            break
                        }
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (error: Throwable) {
                Log.e(TAG, "ASR session failed; recording audio remains active", error)
            } finally {
                stream.release()
                sessionActive.set(false)
            }
        }

        private fun resampleForModel(
            samples: ShortArray,
            count: Int,
            sampleRate: Int,
        ): ShortArray {
            val resampled = if (sampleRate == MODEL_SAMPLE_RATE) {
                samples.copyOf(count)
            } else if (sampleRate == 48_000) {
                val outputCount = count / 3
                ShortArray(outputCount) { index ->
                    val source = index * 3
                    (
                        (samples[source].toInt() +
                            samples[source + 1].toInt() +
                            samples[source + 2].toInt()) / 3
                        ).toShort()
                }
            } else {
                val outputCount = (count.toLong() * MODEL_SAMPLE_RATE / sampleRate)
                    .toInt()
                    .coerceAtLeast(1)
                ShortArray(outputCount) { index ->
                    val source = (index.toLong() * sampleRate / MODEL_SAMPLE_RATE)
                        .toInt()
                        .coerceAtMost(count - 1)
                    samples[source]
                }
            }
            return applyRecognitionGain(resampled)
        }

        private fun applyRecognitionGain(samples: ShortArray): ShortArray {
            if (samples.isEmpty()) return samples
            var squareSum = 0.0
            samples.forEach { sample ->
                squareSum += sample.toDouble() * sample
            }
            val rms = kotlin.math.sqrt(squareSum / samples.size)
            val desiredGain = if (rms < MIN_SPEECH_RMS) {
                1f
            } else {
                (TARGET_RECOGNITION_RMS / rms).toFloat()
                    .coerceIn(1f, MAX_RECOGNITION_GAIN)
            }
            recognitionGain = recognitionGain * 0.72f + desiredGain * 0.28f
            if (recognitionGain < 1.05f) return samples

            return ShortArray(samples.size) { index ->
                (samples[index] * recognitionGain)
                    .toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            }
        }
    }

    private sealed interface QueueItem {
        data class Audio(val samples: ShortArray) : QueueItem
        data object End : QueueItem
    }

    private companion object {
        const val TAG = "LenslineAsr"
        const val MODEL_SAMPLE_RATE = 16_000
        const val MAX_QUEUED_CHUNKS = 40
        const val ASR_JOIN_TIMEOUT_MS = 2_000L
        const val MIN_SPEECH_RMS = 90.0
        const val TARGET_RECOGNITION_RMS = 2_600.0
        const val MAX_RECOGNITION_GAIN = 8f
    }
}
