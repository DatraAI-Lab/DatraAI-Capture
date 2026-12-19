package ai.datra.trinetcapture

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.panoculon.trinet.sdk.playback.ImuFileReader
import com.panoculon.trinet.sdk.playback.VtsFileReader
import com.panoculon.trinet.sdk.recording.ImuFileWriter
import com.panoculon.trinet.sdk.recording.TmfUdtaWriter
import com.panoculon.trinet.sdk.recording.VtsFileWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

internal class TakeStartTrimmer(private val context: Context) {
    data class Result(
        val cameras: List<JSONObject>,
        val files: StartTrimFiles,
        val firstFrameSpreadNs: Long,
    )

    suspend fun trim(
        take: File,
        cameras: List<JSONObject>,
        cutoffNs: Long,
    ): Result {
        val files = StartTrimFiles(take)
        files.prepare()
        try {
            val firstFrames = cameras.map { camera ->
                check(camera.getInt("video_frames") > 0) { "${camera.getString("camera")} has no video to align." }
                camera.getLong("first_host_frame_elapsed_ns")
            }
            val referenceCamera = firstFrames.indexOf(cutoffNs)
            check(referenceCamera >= 0) { "The reference starting frame is missing." }
            val sourceTimes = cameras.map { File(take, it.getString("host_frame_times")) }
            val candidates = firstFrames.mapIndexed { index, firstNs ->
                if (firstNs == cutoffNs) listOf(firstNs)
                else framesAroundReference(sourceTimes[index], cutoffNs)
            }
            val selectedStarts = checkNotNull(matchStartFrames(candidates, referenceCamera)).timestamps

            val reports = cameras.mapIndexed { index, camera ->
                val frameCount = camera.getInt("video_frames")
                val firstNs = firstFrames[index]
                val selectedNs = selectedStarts[index]
                if (firstNs == selectedNs) return@mapIndexed camera
                val source = File(take, camera.getString("recording_folder"))
                val inputTimes = sourceTimes[index]
                val stagedCamera = File(files.replacements, camera.getString("camera"))
                val stagedRecording = File(stagedCamera, source.name)
                check(stagedRecording.mkdirs()) { "Unable to create the trimmed recording folder." }

                val trim = trimHostTimes(inputTimes, File(stagedCamera, inputTimes.name), selectedNs, frameCount)
                check(trim.firstHostNs == selectedNs) { "The selected starting frame is missing from the timestamps." }
                val sourceVideo = File(source, "video.mp4")
                val outputVideo = File(stagedRecording, "video.mp4")
                val sourceTrack = readVideoTrack(sourceVideo, trim.removedFrames)
                check(sourceTrack.frames == frameCount) { "MP4 and host frame counts do not match." }
                exportClip(sourceVideo, outputVideo, sourceTrack.selectedPtsUs)
                val outputTrack = readVideoTrack(outputVideo, 0)
                check(outputTrack.frames == frameCount - trim.removedFrames && outputTrack.firstIsKeyframe) {
                    "Trimmed MP4 does not start at the requested frame."
                }
                check(outputTrack.audio == sourceTrack.audio) { "Trimming changed audio track availability." }

                val startCameraNs = trimFrameSidecar(source, stagedRecording, trim.removedFrames, frameCount)
                val imuCount = trimImuSidecar(source, stagedRecording, startCameraNs)
                val metadata = JSONObject(File(source, "meta.json").readText())
                val calibration = File(source, ALIGNMENT_CALIBRATION_FILE).takeIf { it.isFile }?.readBytes()
                check(calibration != null || !metadata.optBoolean("has_embedded_calibration")) {
                    "Could not recover the camera calibration for the trimmed recording."
                }
                val embedded = TmfUdtaWriter.fold(outputVideo, camera.optString("serial").takeUnless { it == "null" }, calibration)
                File(stagedRecording, "meta.json").writeText(metadata.put("has_embedded_calibration", embedded).toString(2))
                if (!embedded && calibration != null) {
                    File(stagedRecording, "calibration.bin").writeBytes(calibration)
                }

                JSONObject(camera.toString()).apply {
                    put("first_host_frame_elapsed_ns", trim.firstHostNs)
                    put("video_frames", outputTrack.frames)
                    put("imu_samples", imuCount)
                    put("audio_track", outputTrack.audio)
                    put("pre_trim_timing", remove("timing") ?: JSONObject.NULL)
                    put("start_trim", JSONObject().apply {
                        put("removed_video_frames", trim.removedFrames)
                        put("removed_imu_samples", camera.getLong("imu_samples") - imuCount)
                        put("clip_start_pts_us", sourceTrack.selectedPtsUs)
                        put("original_first_host_elapsed_ns", firstNs)
                        put("output_start_offset_ns", trim.firstHostNs - cutoffNs)
                    })
                }
            }
            val starts = reports.map { it.getLong("first_host_frame_elapsed_ns") }
            files.publish()
            return Result(reports, files, starts.max() - starts.min())
        } catch (error: Exception) {
            try {
                files.rollback()
            } catch (rollbackError: Exception) {
                throw StartTrimRecoveryException(error, rollbackError)
            }
            throw error
        }
    }

    private fun readVideoTrack(file: File, selectedFrame: Int): VideoTrack {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val mimeTypes = (0 until extractor.trackCount).map { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) }
            val videoIndex = mimeTypes.indexOfFirst { it?.startsWith("video/") == true }
            check(videoIndex >= 0) { "MP4 has no video track." }
            extractor.selectTrack(videoIndex)
            val firstIsKeyframe = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
            var count = 0
            var selectedPtsUs = -1L
            var previousPtsUs = -1L
            while (extractor.sampleTime >= 0L) {
                val ptsUs = extractor.sampleTime
                check(ptsUs > previousPtsUs) { "MP4 video timestamps are repeated or out of order." }
                if (count == selectedFrame) selectedPtsUs = ptsUs
                previousPtsUs = ptsUs
                count++
                extractor.advance()
            }
            check(selectedPtsUs >= 0L) { "Selected video frame was not found in the MP4." }
            return VideoTrack(count, selectedPtsUs, firstIsKeyframe, mimeTypes.any { it?.startsWith("audio/") == true })
        } finally {
            extractor.release()
        }
    }

    @OptIn(UnstableApi::class)
    private suspend fun exportClip(source: File, output: File, startUs: Long) = withContext(Dispatchers.Main) {
        val completion = CompletableDeferred<Unit>()
        val encoderFactory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder().setBitrate(TRIMMED_VIDEO_BITRATE_BPS).build(),
            )
            .build()
        val transformer = Transformer.Builder(context)
            .setEncoderFactory(encoderFactory)
            .setVideoMimeType(MediaFormat.MIMETYPE_VIDEO_AVC)
            .setEnsureFileStartsOnVideoFrameEnabled(true)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    completion.complete(Unit)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException,
                ) {
                    completion.completeExceptionally(exportException)
                }
            })
            .build()
        val start = MediaItem.ClippingConfiguration.Builder().setStartPositionUs(startUs).build()
        val item = MediaItem.Builder().setUri(Uri.fromFile(source)).setClippingConfiguration(start).build()
        try {
            transformer.start(item, output.absolutePath)
            completion.await()
        } finally {
            if (!completion.isCompleted) transformer.cancel()
        }
    }

    private data class VideoTrack(val frames: Int, val selectedPtsUs: Long, val firstIsKeyframe: Boolean, val audio: Boolean)

    private companion object {
        const val TRIMMED_VIDEO_BITRATE_BPS = 15_000_000
    }
}

internal data class HostTrim(val removedFrames: Int, val firstHostNs: Long)

/** The adjacent frames bound every useful choice when the reference frame is fixed. */
internal fun framesAroundReference(source: File, referenceNs: Long): List<Long> =
    source.bufferedReader().use { input ->
        check(input.readLine() == "frame_index,host_elapsed_ns") { "Unrecognized frame timestamp CSV." }
        var previous: Long? = null
        for (row in input.lineSequence()) {
            val timestamp = row.substringAfter(',').toLong()
            check(previous?.let { timestamp >= it } != false) { "Frame receipt timestamps went backward." }
            if (timestamp == referenceNs) return@use listOf(timestamp)
            if (timestamp > referenceNs) return@use listOfNotNull(previous, timestamp)
            previous = timestamp
        }
        error("Video ended before the common start.")
    }

internal fun trimHostTimes(source: File, output: File, cutoffNs: Long, frameCount: Int): HostTrim {
    var frames = 0
    var removed = 0
    var firstNs: Long? = null
    source.bufferedReader().use { input ->
        check(input.readLine() == "frame_index,host_elapsed_ns") { "Unrecognized frame timestamp CSV." }
        output.bufferedWriter().use { writer ->
            writer.appendLine("frame_index,host_elapsed_ns")
            input.lineSequence().forEach { row ->
                val (index, timestamp) = row.split(',', limit = 2)
                check(index.toInt() == frames) { "Frame timestamp indices are out of order." }
                val hostNs = timestamp.toLong()
                if (hostNs < cutoffNs) {
                    check(firstNs == null) { "Frame receipt timestamps went backward after the trim point." }
                    removed++
                } else {
                    if (firstNs == null) firstNs = hostNs
                    writer.appendLine("${frames - removed},$hostNs")
                }
                frames++
            }
        }
    }
    check(frameCount == frames) { "Frame timestamp CSV count does not match the recorder." }
    return HostTrim(removed, checkNotNull(firstNs) { "Video ended before the common start." })
}


internal fun trimFrameSidecar(source: File, output: File, skip: Int, frameCount: Int): Long =
    VtsFileReader(File(source, "frames.bin")).use { reader ->
        check(reader.entryCount == frameCount) { "Video and SDK frame timestamp counts do not match." }
        VtsFileWriter(File(output, "frames.bin"), reader.fps).use { writer ->
            for (index in skip until reader.entryCount) {
                writer.append(reader.entryAt(index).copy(frameNumber = (index - skip).toLong()))
            }
        }
        reader.entryAt(skip).sofTimestampNs.also { check(it > 0L) { "Missing SDK timestamp at the trim point." } }
    }

internal fun trimImuSidecar(source: File, output: File, cutoffNs: Long): Long =
    ImuFileReader(File(source, "imu.bin")).use { reader ->
        var written = 0L
        if (reader.sampleCount > 0) {
            val firstNs = reader.sampleAt(0).timestampNs
            val lastNs = reader.sampleAt(reader.sampleCount - 1).timestampNs
            check(cutoffNs in (firstNs - 100_000_000L)..lastNs) {
                "The video trim timestamp is outside the IMU recording clock range."
            }
        }
        ImuFileWriter(
            File(output, "imu.bin"), reader.sampleRateHz, reader.accelFs, reader.gyroFs,
            reader.frameSyncEnabled, reader.deviceId,
        ).use { writer ->
            writer.note(reader.version)
            for (index in 0 until reader.sampleCount) {
                val sample = reader.sampleAt(index)
                if (sample.timestampNs >= cutoffNs) {
                    writer.append(sample)
                    written++
                }
            }
        }
        check(written > 0L || reader.sampleCount == 0) { "No IMU samples remain after the video trim point." }
        written
    }


internal const val ALIGNMENT_CALIBRATION_FILE = ".alignment_calibration.bin"
