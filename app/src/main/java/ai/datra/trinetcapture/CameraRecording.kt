package ai.datra.trinetcapture

import android.content.Context
import android.hardware.usb.UsbManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import com.panoculon.trinet.sdk.device.TrinetDevice
import com.panoculon.trinet.sdk.health.StreamHealth
import com.panoculon.trinet.sdk.model.TrinetGeneration
import com.panoculon.trinet.sdk.playback.ImuFileReader
import com.panoculon.trinet.sdk.playback.VtsFileReader
import com.panoculon.trinet.sdk.recording.RecordingHandle
import com.panoculon.trinet.sdk.recording.RecordingState
import com.panoculon.trinet.sdk.recording.TrinetRecorder
import com.panoculon.trinet.sdk.session.SessionConfig
import com.panoculon.trinet.sdk.session.TrinetSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicLong

internal class CameraRecording(
    private val context: Context,
    private val usbName: String,
    private val folder: File,
    probeEnabled: Boolean,
    private val onStatus: (String) -> Unit,
    private val onFailure: (String) -> Unit,
    private val onReady: () -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recorderReady = CompletableDeferred<Pair<TrinetRecorder, RecordingHandle>>()
    private val lastFrameNs = AtomicLong()
    private val videoFilter = H264RecordingFilter()
    private val probe = if (probeEnabled) ByteArrayOutputStream() else null
    private val hostTimes = File(folder, "host_frame_times.csv")
    private var probeFull = false
    private var probeUnits = 0
    private var accessUnits = 0L
    private var firstHostFrameNs = 0L
    private var expectsAudio = false
    private var firmware: String? = null
    private var device: TrinetDevice? = null
    private var session: TrinetSession? = null
    private var handle: RecordingHandle? = null
    private var framesJob: Job? = null
    @Volatile private var lastSdkError: String? = null
    @Volatile private var problem: String? = null

    fun start() {
        onStatus("Starting stream")
        val usb = checkNotNull(context.getSystemService(UsbManager::class.java))
        val usbDevice = checkNotNull(usb.deviceList[usbName]) { "USB camera disconnected." }
        val camera = TrinetDevice(usbDevice, usb).also { device = it }
        val stream = camera.open(
            SessionConfig(width = 3840, height = 1080, fps = CAPTURE_FPS, fallbackWidth = 1920, fallbackHeight = 1080),
        ).also { session = it }
        val generationCode = camera.getGeneration()
        val generation = TrinetGeneration.fromCode(generationCode)
        expectsAudio = generation.hasAudio
        firmware = camera.getFirmwareVersion()
        val info = camera.info
        val calibration = camera.getCalibrationBlob()

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            stream.errors.collect { error ->
                lastSdkError = error
                Log.w("TrinetStream", "$usbName: $error")
            }
        }
        scope.launch {
            stream.health.collect { health ->
                Log.d("TrinetStream", "$usbName: $health")
            }
        }
        framesJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            collectFrames(stream)
        }

        check(stream.start()) { lastSdkError ?: "The SDK could not start the H.264 stream." }
        val recorder = TrinetRecorder(
            rootDir = folder,
            width = stream.negotiatedWidth,
            height = stream.negotiatedHeight,
            fps = CAPTURE_FPS,
            sampleRateHz = generation.nominalImuRateHz,
            device = TrinetRecorder.DeviceMeta(
                vendorId = info.vendorId,
                productId = info.productId,
                serial = info.serial,
                firmwareVersion = firmware,
                generation = generationCode,
                calibrationBlob = calibration,
            ),
        )
        val recording = recorder.start().also { handle = it }
        recorderReady.complete(recorder to recording)
        scope.launch {
            recording.state.collect { state ->
                if (state is RecordingState.Failed) noteProblem(reason(state.error))
            }
        }
        scope.launch {
            while (true) {
                delay(1000)
                val lastFrame = lastFrameNs.get()
                when {
                    usb.deviceList[usbName] == null -> noteProblem("USB disconnected")
                    lastFrame != 0L && SystemClock.elapsedRealtimeNanos() - lastFrame >= STALL_NS ->
                        noteProblem("Video stalled during recording")
                }
            }
        }
    }

    private suspend fun collectFrames(stream: TrinetSession) {
        try {
            hostTimes.bufferedWriter().use { times ->
                times.appendLine("frame_index,host_elapsed_ns")
                stream.frames.collect { frame ->
                    val receivedAt = SystemClock.elapsedRealtimeNanos()
                    observeAccessUnit(frame.annexB)
                    val accessUnit = videoFilter.forRecording(frame.annexB) ?: return@collect
                    val (recorder, recording) = recorderReady.await()
                    val previous = recording.state.value as? RecordingState.Active ?: return@collect
                    recorder.submitAccessUnit(accessUnit, frame.ptsUs)
                    val state = recording.state.value as? RecordingState.Active ?: return@collect
                    if (state.rejectedFrames > previous.rejectedFrames) videoFilter.rejectUnit()
                    if (state.frameCount == previous.frameCount) return@collect
                    times.appendLine("${previous.frameCount},$receivedAt")
                    lastFrameNs.set(receivedAt)
                    if (firstHostFrameNs == 0L) {
                        firstHostFrameNs = receivedAt
                        onStatus("${stream.negotiatedWidth}×${stream.negotiatedHeight} streaming")
                        onReady()
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            noteProblem(reason(error))
        }
    }

    suspend fun finish(): JSONObject {
        framesJob?.cancelAndJoin()
        scope.cancel()
        val recording = handle
        val stream = session
        val serial = device?.info?.serial
        val health = stream?.health?.value
        val dropped = stream?.droppedFrames ?: 0L
        try {
            recording?.stop()
        } catch (error: Exception) {
            noteProblem(reason(error))
        } finally {
            runCatching { stream?.close() }
            runCatching { device?.close() }
        }
        val stopped = recording?.state?.value as? RecordingState.Stopped
        val tracks = recording?.videoFile?.let(::mediaTracks)
        val probeFile = saveProbe()
        if (videoFilter.incompleteUnits > 0) {
            noteProblem("Incomplete H.264 frames were skipped. Video and sensor data may have gaps.")
        }
        val timing = recording?.takeIf { stopped != null }?.let(::checkTiming)
        if (recording == null || stopped == null || stopped.frameCount == 0L) {
            noteProblem("No usable video frames finalized")
        } else if (stopped.sampleCount == 0L) {
            noteProblem("No IMU samples in the recording")
        } else if (listOf(recording.imuFile, recording.vtsFile, recording.metaFile).any { it.length() == 0L }) {
            noteProblem("One or more recording sidecars are missing")
        } else if (tracks?.video != true) {
            noteProblem("MP4 has no readable video track")
        } else if (expectsAudio && !tracks.audio) {
            noteProblem("This camera normally provides audio, but the AAC track is missing")
        }
        if (health != null && (health.corruptFrames > 0 || health.oversizeFrames > 0 || dropped > 0 ||
                (health.native?.packetErrors ?: 0L) > 0L)
        ) {
            noteProblem("The SDK reported corrupt, dropped, or oversize data")
        }
        val takeFolder = checkNotNull(folder.parentFile)
        return JSONObject().apply {
            put("serial", serial ?: JSONObject.NULL)
            put("camera_firmware", firmware ?: JSONObject.NULL)
            put("recording_folder", recording?.folder?.relativeTo(takeFolder)?.invariantSeparatorsPath ?: JSONObject.NULL)
            put("first_host_frame_elapsed_ns", firstHostFrameNs.takeIf { it != 0L } ?: JSONObject.NULL)
            put("host_frame_times", hostTimes.takeIf { it.isFile }?.relativeTo(takeFolder)?.invariantSeparatorsPath ?: JSONObject.NULL)
            put("video_frames", stopped?.frameCount ?: 0L)
            put("imu_samples", stopped?.sampleCount ?: 0L)
            put("audio_track", tracks?.audio ?: JSONObject.NULL)
            put("requested_fps", CAPTURE_FPS)
            put("input_access_units", accessUnits)
            put("incomplete_h264_units", videoFilter.incompleteUnits)
            put("h264_frames_skipped_until_keyframe", videoFilter.skippedFrames)
            put("raw_h264_prefix", probeFile?.relativeTo(takeFolder)?.invariantSeparatorsPath ?: JSONObject.NULL)
            put("raw_h264_access_units", probeUnits)
            put("stream_health", health?.let { healthReport(it, dropped) } ?: JSONObject.NULL)
            put("sdk_stream_error", lastSdkError ?: JSONObject.NULL)
            put("timing", timing ?: JSONObject.NULL)
            put("error", problem ?: JSONObject.NULL)
        }
    }

    @Synchronized
    fun noteProblem(detail: String) {
        if (problem != null) return
        problem = detail
        onFailure(detail)
    }

    private fun observeAccessUnit(annexB: ByteArray) {
        accessUnits++
        val buffer = probe ?: return
        if (probeFull) return
        if (probeUnits >= PROBE_MAX_UNITS || annexB.size > PROBE_MAX_BYTES - buffer.size()) {
            probeFull = true
            return
        }
        buffer.write(annexB)
        probeUnits++
    }

    private fun saveProbe(): File? {
        val buffer = probe ?: return null
        if (buffer.size() == 0) return null
        return try {
            File(folder, "before_mux.h264").also { file ->
                file.outputStream().buffered().use { buffer.writeTo(it) }
            }
        } catch (error: Exception) {
            noteProblem("Could not save the raw H.264 diagnostic. ${reason(error)}")
            null
        }
    }

    private fun reason(error: Throwable): String = error.message ?: error.javaClass.simpleName

    private data class MediaTracks(val video: Boolean, val audio: Boolean)

    private fun checkTiming(handle: RecordingHandle): JSONObject? = try {
        val frames = VtsFileReader(handle.vtsFile).use { reader ->
            measureTiming(reader.entryCount) { reader.entryAt(it).sofTimestampNs }
        }
        val imu = ImuFileReader(handle.imuFile).use { reader ->
            measureTiming(reader.sampleCount) { reader.sampleAt(it).timestampNs }
        }
        if (frames.count == 0 || imu.count == 0 || frames.invalid > 0 || imu.invalid > 0 ||
            frames.backwards > 0 || imu.backwards > 0 || frames.gaps > 0 || imu.gaps > 0
        ) {
            noteProblem("Video or IMU timestamps contain gaps or invalid values")
        }
        JSONObject().apply {
            put("gap_threshold_ms", GAP_NS / 1_000_000L)
            put("frames", frames.report())
            put("imu", imu.report())
        }
    } catch (error: Exception) {
        noteProblem("Could not read the timestamp sidecars. ${reason(error)}")
        null
    }

    private fun healthReport(health: StreamHealth, sessionDropped: Long): JSONObject = JSONObject().apply {
        put("transport", health.transport.toString())
        put("fps_in_last_snapshot", health.fpsIn.takeIf { it.isFinite() } ?: JSONObject.NULL)
        put("fps_out_last_snapshot", health.fpsOut.takeIf { it.isFinite() } ?: JSONObject.NULL)
        put("dropped_frames", maxOf(health.droppedFrames, sessionDropped))
        put("corrupt_frames", health.corruptFrames)
        put("oversize_frames", health.oversizeFrames)
        health.native?.let { native ->
            put("native_packet_errors", native.packetErrors)
            put("native_bad_headers", native.bogusHeaderPackets)
            put("native_error_bit_packets", native.errorBitPackets)
            put("native_stalls", native.stalls)
        }
    }

    private fun mediaTracks(file: File): MediaTracks? {
        if (!file.isFile || file.length() == 0L) return null
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val types = (0 until extractor.trackCount).mapNotNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
            }
            MediaTracks(
                video = types.any { it.startsWith("video/") },
                audio = types.any { it == MediaFormat.MIMETYPE_AUDIO_AAC },
            )
        } catch (_: Exception) {
            null
        } finally {
            extractor.release()
        }
    }


    private companion object {
        const val CAPTURE_FPS = 30
        const val STALL_NS = 6_000_000_000L
        const val PROBE_MAX_BYTES = 8 * 1024 * 1024
        const val PROBE_MAX_UNITS = 150
    }
}

private const val GAP_NS = 100_000_000L

private inline fun measureTiming(count: Int, timestampAt: (Int) -> Long): TimestampCheck {
    var invalid = 0
    var backwards = 0
    var gaps = 0
    var largest = 0L
    var previous = 0L
    for (index in 0 until count) {
        val timestamp = timestampAt(index)
        if (timestamp <= 0L) {
            invalid++
            continue
        }
        if (previous != 0L) {
            if (timestamp <= previous) {
                backwards++
            } else {
                val delta = timestamp - previous
                largest = maxOf(largest, delta)
                if (delta > GAP_NS) gaps++
            }
        }
        previous = timestamp
    }
    return TimestampCheck(count, invalid, backwards, gaps, largest)
}

private data class TimestampCheck(
    val count: Int,
    val invalid: Int,
    val backwards: Int,
    val gaps: Int,
    val largestGapNs: Long,
) {
    fun report(): JSONObject = JSONObject().apply {
        put("count", count)
        put("nonpositive_timestamps", invalid)
        put("nonincreasing_timestamps", backwards)
        put("gaps_above_threshold", gaps)
        put("largest_gap_ms", largestGapNs / 1_000_000.0)
    }
}
