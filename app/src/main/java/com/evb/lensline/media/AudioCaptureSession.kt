package com.evb.lensline.media

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.util.Log
import com.evb.lensline.asr.EmbeddedAsr
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

data class AudioCaptureResult(
    val file: File,
    val sampleCount: Long,
    val error: Throwable?,
) {
    val isUsable: Boolean
        get() = error == null && sampleCount > 0 && file.length() > 0
}

class AudioCaptureSession @SuppressLint("MissingPermission") constructor(
    private val outputFile: File,
    private val speechSession: EmbeddedAsr.Session?,
) {
    private val running = AtomicBoolean(true)
    private val completion = CountDownLatch(1)
    private val audioRecord: AudioRecord
    private val automaticGainControl: AutomaticGainControl?
    @Volatile
    private var result: AudioCaptureResult? = null
    private var captureThread: Thread? = null

    init {
        val channelMask = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimumBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelMask, encoding)
        require(minimumBytes > 0) { "The microphone does not support 48 kHz mono PCM" }

        audioRecord = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setEncoding(encoding)
                    .setChannelMask(channelMask)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minimumBytes * 3, PCM_CHUNK_SAMPLES * 6))
            .build()

        check(audioRecord.state == AudioRecord.STATE_INITIALIZED) {
            "Unable to initialize the microphone"
        }
        automaticGainControl = try {
            if (AutomaticGainControl.isAvailable()) {
                AutomaticGainControl.create(audioRecord.audioSessionId)?.apply {
                    enabled = true
                }
            } else {
                null
            }
        } catch (error: Throwable) {
            Log.w(TAG, "System automatic gain control could not be enabled", error)
            null
        }
        Log.i(
            TAG,
            "Microphone prepared with VOICE_RECOGNITION source; " +
                "systemAgc=${automaticGainControl?.enabled == true}",
        )
    }

    fun start() {
        check(captureThread == null) { "Audio capture has already started" }
        captureThread = thread(
            start = true,
            isDaemon = true,
            name = "Lensline-Audio",
        ) {
            captureAndEncode()
        }
    }

    fun requestStop() {
        running.set(false)
    }

    fun awaitResult(timeoutSeconds: Long = 15): AudioCaptureResult {
        if (!completion.await(timeoutSeconds, TimeUnit.SECONDS)) {
            requestStop()
            return AudioCaptureResult(
                file = outputFile,
                sampleCount = 0,
                error = IllegalStateException("Timed out while finalizing recorded audio"),
            )
        }
        return checkNotNull(result)
    }

    private fun captureAndEncode() {
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var outputTrack = -1
        var sampleCount = 0L
        var failure: Throwable? = null
        val bufferInfo = MediaCodec.BufferInfo()

        try {
            outputFile.parentFile?.mkdirs()
            if (outputFile.exists() && !outputFile.delete()) {
                error("Unable to replace temporary audio file")
            }
            val format = MediaFormat.createAudioFormat(MIME_TYPE, SAMPLE_RATE, CHANNEL_COUNT).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AAC_BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PCM_CHUNK_SAMPLES * 2)
            }
            codec = MediaCodec.createEncoderByType(MIME_TYPE).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = MediaMuxer(
                outputFile.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            )

            audioRecord.startRecording()
            check(audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "Microphone did not enter the recording state"
            }

            val pcm = ShortArray(PCM_CHUNK_SAMPLES)
            while (running.get()) {
                val inputIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val read = audioRecord.read(
                        pcm,
                        0,
                        pcm.size,
                        AudioRecord.READ_BLOCKING,
                    )
                    if (read < 0) error("Microphone read failed with code $read")
                    if (read > 0) {
                        val input = checkNotNull(codec.getInputBuffer(inputIndex))
                        input.clear()
                        input.order(ByteOrder.LITTLE_ENDIAN)
                        repeat(read) { input.putShort(pcm[it]) }
                        val presentationTimeUs = sampleCount * 1_000_000L / SAMPLE_RATE
                        codec.queueInputBuffer(
                            inputIndex,
                            0,
                            read * 2,
                            presentationTimeUs,
                            0,
                        )
                        speechSession?.offer(pcm, read, SAMPLE_RATE)
                        sampleCount += read
                    }
                }

                val drain = drainCodec(codec, muxer, bufferInfo, outputTrack, muxerStarted)
                outputTrack = drain.trackIndex
                muxerStarted = drain.muxerStarted
            }

            val eosInputIndex = waitForInputBuffer(codec)
            codec.queueInputBuffer(
                eosInputIndex,
                0,
                0,
                sampleCount * 1_000_000L / SAMPLE_RATE,
                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
            )

            var eosSeen = false
            while (!eosSeen) {
                val drain = drainCodec(codec, muxer, bufferInfo, outputTrack, muxerStarted)
                outputTrack = drain.trackIndex
                muxerStarted = drain.muxerStarted
                eosSeen = drain.endOfStream
            }
        } catch (error: Throwable) {
            failure = error
            Log.e(TAG, "Audio capture or AAC encoding failed", error)
        } finally {
            running.set(false)
            try {
                if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    audioRecord.stop()
                }
            } catch (_: Throwable) {
                // Continue cleanup.
            }
            automaticGainControl?.release()
            audioRecord.release()
            speechSession?.close()
            try {
                codec?.stop()
            } catch (_: Throwable) {
                // Continue cleanup.
            }
            codec?.release()
            if (muxerStarted) {
                try {
                    muxer?.stop()
                } catch (error: Throwable) {
                    if (failure == null) failure = error
                }
            }
            muxer?.release()
            result = AudioCaptureResult(outputFile, sampleCount, failure)
            completion.countDown()
            Log.i(TAG, "Audio capture finalized; samples=$sampleCount success=${failure == null}")
        }
    }

    private fun drainCodec(
        codec: MediaCodec,
        muxer: MediaMuxer,
        info: MediaCodec.BufferInfo,
        currentTrack: Int,
        isMuxerStarted: Boolean,
    ): DrainResult {
        var track = currentTrack
        var started = isMuxerStarted
        var endOfStream = false

        while (true) {
            val outputIndex = codec.dequeueOutputBuffer(info, 0)
            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    check(!started) { "AAC encoder changed format twice" }
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    started = true
                }

                outputIndex >= 0 -> {
                    val encoded = checkNotNull(codec.getOutputBuffer(outputIndex))
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        info.size = 0
                    }
                    if (info.size > 0) {
                        check(started) { "AAC data arrived before its output format" }
                        encoded.position(info.offset)
                        encoded.limit(info.offset + info.size)
                        muxer.writeSampleData(track, encoded, info)
                    }
                    endOfStream = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(outputIndex, false)
                    if (endOfStream) break
                }
            }
        }
        return DrainResult(track, started, endOfStream)
    }

    private fun waitForInputBuffer(codec: MediaCodec): Int {
        repeat(100) {
            val index = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
            if (index >= 0) return index
        }
        error("AAC encoder did not accept end-of-stream")
    }

    private data class DrainResult(
        val trackIndex: Int,
        val muxerStarted: Boolean,
        val endOfStream: Boolean,
    )

    private companion object {
        const val TAG = "LenslineAudio"
        const val MIME_TYPE = MediaFormat.MIMETYPE_AUDIO_AAC
        const val SAMPLE_RATE = 48_000
        const val CHANNEL_COUNT = 1
        const val AAC_BIT_RATE = 96_000
        const val PCM_CHUNK_SAMPLES = 960
        const val CODEC_TIMEOUT_US = 10_000L
    }
}
