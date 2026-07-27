package com.evb.lensline.media

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PublishedRecording(
    val uri: Uri,
    val displayName: String,
    val hasAudio: Boolean,
    val warning: String?,
)

class RecordingFinalizer(private val context: Context) {
    fun finalizeAndPublish(
        videoFile: File,
        audioResult: AudioCaptureResult,
        workingDirectory: File,
    ): PublishedRecording {
        require(videoFile.exists() && videoFile.length() > 0) {
            "The camera did not produce a recoverable video file"
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        if (!audioResult.isUsable) {
            val warning = buildString {
                append("Microphone audio could not be finalized. ")
                append("The camera video was preserved as a clearly marked silent recovery file.")
                audioResult.error?.message?.takeIf { it.isNotBlank() }?.let {
                    append(" Details: ")
                    append(it)
                }
            }
            val name = "Lensline_${timestamp}_RECOVERED_SILENT.mp4"
            val uri = publishFile(videoFile, name)
            cleanup(videoFile)
            cleanup(audioResult.file)
            return PublishedRecording(uri, name, hasAudio = false, warning = warning)
        }

        val muxed = File(workingDirectory, "muxed-$timestamp.mp4")
        return try {
            mux(videoFile, audioResult.file, muxed)
            verifyTracks(muxed, requireAudio = true)
            val name = "Lensline_$timestamp.mp4"
            val uri = publishFile(muxed, name)
            PublishedRecording(uri, name, hasAudio = true, warning = null)
        } catch (error: Throwable) {
            Log.e(TAG, "Audio/video mux failed; preserving silent camera file", error)
            val name = "Lensline_${timestamp}_RECOVERED_SILENT.mp4"
            val uri = publishFile(videoFile, name)
            PublishedRecording(
                uri = uri,
                displayName = name,
                hasAudio = false,
                warning = "Audio/video finalization failed, so the camera video was preserved " +
                    "as a clearly marked silent recovery file. Details: ${error.message}",
            )
        } finally {
            cleanup(muxed)
            cleanup(videoFile)
            cleanup(audioResult.file)
        }
    }

    private fun mux(videoFile: File, audioFile: File, outputFile: File) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)
            val videoSourceTrack = findTrack(videoExtractor, "video/")
            val audioSourceTrack = findTrack(audioExtractor, "audio/")
            check(videoSourceTrack >= 0) { "No video track was found in the camera output" }
            check(audioSourceTrack >= 0) { "No AAC track was found in the microphone output" }

            outputFile.parentFile?.mkdirs()
            cleanup(outputFile)
            muxer = MediaMuxer(
                outputFile.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            )
            val rotation = readRotation(videoFile)
            if (rotation != 0) muxer.setOrientationHint(rotation)
            val videoTargetTrack = muxer.addTrack(videoExtractor.getTrackFormat(videoSourceTrack))
            val audioTargetTrack = muxer.addTrack(audioExtractor.getTrackFormat(audioSourceTrack))
            muxer.start()

            copyTrack(videoExtractor, videoSourceTrack, muxer, videoTargetTrack)
            copyTrack(audioExtractor, audioSourceTrack, muxer, audioTargetTrack)
            muxer.stop()
            muxer.release()
            muxer = null
        } finally {
            videoExtractor.release()
            audioExtractor.release()
            try {
                muxer?.release()
            } catch (_: Throwable) {
                // The caller will publish the recoverable camera file.
            }
        }
    }

    private fun copyTrack(
        extractor: MediaExtractor,
        sourceTrack: Int,
        muxer: MediaMuxer,
        targetTrack: Int,
    ) {
        extractor.selectTrack(sourceTrack)
        extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        val buffer = ByteBuffer.allocateDirect(MAX_SAMPLE_BYTES)
        val info = MediaCodec.BufferInfo()
        var firstPresentationTimeUs = -1L

        while (true) {
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            val sampleTime = extractor.sampleTime
            if (firstPresentationTimeUs < 0) firstPresentationTimeUs = sampleTime
            info.set(
                0,
                size,
                (sampleTime - firstPresentationTimeUs).coerceAtLeast(0),
                codecFlagsFor(extractor.sampleFlags),
            )
            muxer.writeSampleData(targetTrack, buffer, info)
            extractor.advance()
        }
        extractor.unselectTrack(sourceTrack)
    }

    private fun publishFile(source: File, displayName: String): Uri {
        verifyTracks(source, requireAudio = !displayName.contains("RECOVERED_SILENT"))
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_MOVIES}/Teleprompter",
            )
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(
            resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values),
        ) { "MediaStore could not create the gallery item" }

        try {
            resolver.openOutputStream(uri, "w").use { output ->
                checkNotNull(output) { "MediaStore did not provide an output stream" }
                source.inputStream().buffered().use { input -> input.copyTo(output) }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1) {
                "MediaStore could not publish the completed file"
            }
            return uri
        } catch (error: Throwable) {
            resolver.delete(uri, null, null)
            throw error
        }
    }

    private fun verifyTracks(file: File, requireAudio: Boolean) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var hasVideo = false
            var hasAudio = false
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                hasVideo = hasVideo || mime.startsWith("video/")
                hasAudio = hasAudio || mime.startsWith("audio/")
            }
            check(hasVideo) { "Finalized MP4 has no video track" }
            if (requireAudio) check(hasAudio) { "Finalized MP4 has no audio track" }
        } finally {
            extractor.release()
        }
    }

    private fun findTrack(extractor: MediaExtractor, prefix: String): Int {
        for (index in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith(prefix)) return index
        }
        return -1
    }

    private fun codecFlagsFor(extractorFlags: Int): Int {
        var codecFlags = 0
        if (extractorFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        if (extractorFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0) {
            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        }
        return codecFlags
    }

    private fun readRotation(file: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull()
                ?: 0
        } finally {
            retriever.release()
        }
    }

    private fun cleanup(file: File) {
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Unable to delete temporary media file: ${file.name}")
        }
    }

    private companion object {
        const val TAG = "LenslineFinalizer"
        const val MAX_SAMPLE_BYTES = 16 * 1024 * 1024
    }
}
