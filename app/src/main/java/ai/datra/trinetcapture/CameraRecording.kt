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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.json.JSONArray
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
    private val onWarning: (String) -> Unit,
    private val onFailure: (String) -> Unit,
    private val onReady: (Long) -> Unit,
    private val onCandidate: (Long) -> Unit,
    private val onRecording: (Long) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val firstFrameSelection = CompletableDeferred<Long>()
    private val frames = Channel<BufferedFrame>(BUFFER_FRAME_LIMIT)
    private val queuedBytes = AtomicLong()
    private var writerJob: Job? = null
    @Volatile private var warmupDeadlineNs = Long.MAX_VALUE
    private var bufferOverflow = false
    private var recorderRejectedFrames = 0L
    private val lastFrameNs = AtomicLong()
    private val lastSavedFrameNs = AtomicLong()
    private val videoFilter = H264RecordingFilter()
    private val probe = if (probeEnabled) ByteArrayOutputStream() else null
    private val hostTimes = File(folder, "host_frame_times.csv")
    private var probeFull = false
    private var probeUnits = 0
    private var accessUnits = 0L
    private var firstInputHostNs: Long? = null
    private var firstInputPtsUs: Long? = null
    private var lastInputPtsUs: Long? = null
    private var nonincreasingInputPts = 0L
    private var inputPtsGaps = 0L
    private var firstHostFrameNs = 0L
    private var expectsAudio = false
    private var firmware: String? = null
    private var calibrationBlob: ByteArray? = null
    private var device: TrinetDevice? = null
    private var session: TrinetSession? = null
    private var handle: RecordingHandle? = null
    private var framesJob: Job? = null
    @Volatile private var lastSdkError: String? = null
    @Volatile private var problem: String? = null
    private val liveWarnings = linkedSetOf<String>()

    private data class BufferedFrame(
        val annexB: ByteArray,
        val ptsUs: Long,
        val hostNs: Long,
        val keyframe: Boolean,
    )

    fun arm(deadlineNs: Long) {
        warmupDeadlineNs = deadlineNs
    }

    fun commit(firstFrameNs: Long) {
        firstFrameSelection.complete(firstFrameNs)
    }

    fun start() {
        onStatus("Starting stream")
        val usb = checkNotNull(context.getSystemService(UsbManager::class.java))
        val usbDevice = checkNotNull(usb.deviceList[usbName]) { "USB camera disconnected." }
        val camera = TrinetDevice(usbDevice, usb).also { device = it }
        val stream = camera.open(
            captureStreamConfig(),
        ).also { session = it }
        val generationCode = camera.getGeneration()
        val generation = TrinetGeneration.fromCode(generationCode)
        expectsAudio = generation.hasAudio
        firmware = camera.getFirmwareVersion()
        val info = camera.info
        val calibration = camera.getCalibrationBlob().also { calibrationBlob = it }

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
        val width = stream.negotiatedWidth
        val height = stream.negotiatedHeight
        val recorderMeta = TrinetRecorder.DeviceMeta(
            vendorId = info.vendorId,
            productId = info.productId,
            serial = info.serial,
            firmwareVersion = firmware,
            generation = generationCode,
            calibrationBlob = calibration,
        )
        writerJob = scope.launch {
            writeFrames(width, height, generation.nominalImuRateHz, recorderMeta)
        }
        scope.launch {
            while (true) {
                delay(1000)
                val lastFrame = lastFrameNs.get()
                val lastSavedFrame = lastSavedFrameNs.get()
                val now = SystemClock.elapsedRealtimeNanos()
                when {
                    usb.deviceList[usbName] == null -> noteProblem("USB disconnected")
                    lastFrame != 0L && now - lastFrame >= STALL_NS ->
                        noteProblem("Video stalled during recording")
                    lastSavedFrame != 0L && now - lastSavedFrame >= STALL_NS ->
                        noteProblem("No video frames were saved in the last six seconds")
                }
                val health = stream.health.value
                if (firstFrameSelection.isCompleted && hasStreamErrors(health, stream.droppedFrames)) {
                    noteWarning("The SDK reported corrupt, dropped, or oversized video data.")
                }
            }
        }
    }

    private suspend fun writeFrames(
        width: Int,
        height: Int,
        sampleRateHz: Int,
        metadata: TrinetRecorder.DeviceMeta,
    ) {
        try {
            val selectedNs = firstFrameSelection.await()
            writeSelectedFrames(selectedNs, width, height, sampleRateHz, metadata)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            noteProblem(reason(error))
        } finally {
            frames.cancel()
        }
    }

    private fun createRecorder(
        width: Int,
        height: Int,
        sampleRateHz: Int,
        metadata: TrinetRecorder.DeviceMeta,
    ) = TrinetRecorder(
        rootDir = folder,
        width = width,
        height = height,
        fps = CAPTURE_FPS,
        sampleRateHz = sampleRateHz,
        device = metadata,
    )

    private suspend fun writeSelectedFrames(
        selectedNs: Long,
        width: Int,
        height: Int,
        sampleRateHz: Int,
        metadata: TrinetRecorder.DeviceMeta,
    ) {
        val recorder = createRecorder(width, height, sampleRateHz, metadata)
        val recording = recorder.start().also { handle = it }
        var needsKeyframe = true
        hostTimes.bufferedWriter().use { times ->
            times.appendLine("frame_index,host_elapsed_ns")
            for (frame in frames) {
                queuedBytes.addAndGet(-frame.annexB.size.toLong())
                if (frame.hostNs < selectedNs || (needsKeyframe && !frame.keyframe)) continue
                val previous = recording.state.value.requireActive()
                if (previous.frameCount == 0L) {
                    check(frame.hostNs == selectedNs) { "The selected starting keyframe is missing." }
                }
                recorder.submitAccessUnit(frame.annexB, frame.ptsUs)
                val state = recording.state.value.requireActive()
                if (state.rejectedFrames > previous.rejectedFrames) {
                    recorderRejectedFrames += state.rejectedFrames - previous.rejectedFrames
                    needsKeyframe = true
                    noteWarning("The recorder rejected incomplete H.264 data.")
                }
                if (state.frameCount == previous.frameCount) {
                    check(previous.frameCount > 0L) { "Recorder rejected the selected starting keyframe." }
                    continue
                }
                needsKeyframe = false
                times.appendLine("${previous.frameCount},${frame.hostNs}")
                lastSavedFrameNs.set(SystemClock.elapsedRealtimeNanos())
                if (previous.frameCount == 0L) {
                    firstHostFrameNs = frame.hostNs
                    onStatus("${width}×${height} recording")
                    onRecording(frame.hostNs)
                }
            }
        }
        check(firstHostFrameNs != 0L) { "The selected starting keyframe did not reach the recorder." }
    }

    private fun RecordingState.requireActive(): RecordingState.Active {
        if (this is RecordingState.Failed) throw error
        return this as? RecordingState.Active ?: error("Recorder is no longer active.")
    }

    private suspend fun collectFrames(stream: TrinetSession) {
        var buffering = false
        try {
            stream.frames.collect { frame ->
                val receivedAt = SystemClock.elapsedRealtimeNanos()
                observeAccessUnit(frame.annexB)
                lastInputPtsUs?.let { previousPtsUs ->
                    val deltaUs = frame.ptsUs - previousPtsUs
                    if (deltaUs <= 0) nonincreasingInputPts++
                    val gap = deltaUs > GAP_NS / 1_000L
                    if (gap) inputPtsGaps++
                    if (firstFrameSelection.isCompleted && (deltaUs <= 0 || gap)) {
                        noteWarning("Incoming video timestamps have gaps or are out of order.")
                    }
                }
                lastInputPtsUs = frame.ptsUs
                if (lastFrameNs.getAndSet(receivedAt) == 0L) {
                    firstInputHostNs = receivedAt
                    firstInputPtsUs = frame.ptsUs
                    onStatus("Receiving video")
                    onReady(receivedAt)
                }
                val eligible = receivedAt >= warmupDeadlineNs
                val incompleteBefore = videoFilter.incompleteUnits
                val accessUnit = videoFilter.forRecording(frame.annexB, includeKeyframeConfiguration = eligible)
                if (firstFrameSelection.isCompleted && videoFilter.incompleteUnits > incompleteBefore) {
                    noteWarning("The camera sent incomplete H.264 data.")
                }
                if (accessUnit == null) return@collect
                if (!eligible || bufferOverflow) return@collect
                val keyframe = videoFilter.isKeyframe
                if (!buffering && !keyframe) return@collect
                val buffered = BufferedFrame(
                    accessUnit, frame.ptsUs, receivedAt, keyframe,
                )
                val bytes = queuedBytes.addAndGet(accessUnit.size.toLong())
                val result = if (bytes <= BUFFER_BYTE_LIMIT) frames.trySend(buffered) else null
                if (result?.isSuccess != true) {
                    queuedBytes.addAndGet(-accessUnit.size.toLong())
                    if (result?.isClosed != true) {
                        bufferOverflow = true
                        frames.close()
                        noteProblem("The recording buffer filled. This camera stopped accepting frames.")
                    }
                    return@collect
                }
                buffering = true
                if (keyframe && !firstFrameSelection.isCompleted) onCandidate(receivedAt)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            noteProblem(reason(error))
        }
    }

    suspend fun finish(): JSONObject {
        framesJob?.cancelAndJoin()
        frames.close()
        if (firstFrameSelection.isCompleted) writerJob?.join() else writerJob?.cancelAndJoin()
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
        if (stopped != null) {
            calibrationBlob?.takeIf { it.isNotEmpty() }?.let { bytes ->
                runCatching { File(stopped.folder, ALIGNMENT_CALIBRATION_FILE).writeBytes(bytes) }
                    .onFailure { Log.w("TrinetStream", "Could not stage camera calibration for trimming", it) }
            }
        }
        if (videoFilter.incompleteUnits + recorderRejectedFrames > 0) {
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
        if (health != null && hasStreamErrors(health, dropped)) {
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
            put("input_timestamps", JSONObject().apply {
                put("first_host_elapsed_ns", firstInputHostNs ?: JSONObject.NULL)
                put("last_host_elapsed_ns", lastFrameNs.get().takeIf { it != 0L } ?: JSONObject.NULL)
                put("first_sdk_pts_us", firstInputPtsUs ?: JSONObject.NULL)
                put("last_sdk_pts_us", lastInputPtsUs ?: JSONObject.NULL)
                put("nonincreasing_sdk_pts", nonincreasingInputPts)
                put("sdk_pts_gaps_above_threshold", inputPtsGaps)
                put("sdk_pts_gap_threshold_ms", GAP_NS / 1_000_000L)
            })
            put("live_capture_warnings", synchronized(this@CameraRecording) { JSONArray(liveWarnings.toList()) })
            put("incomplete_h264_units", videoFilter.incompleteUnits + recorderRejectedFrames)
            put("recording_buffer_overflow", bufferOverflow)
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
    private fun noteWarning(detail: String) {
        if (liveWarnings.add(detail)) onWarning(detail)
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

    private fun hasStreamErrors(health: StreamHealth, sessionDropped: Long): Boolean =
        health.corruptFrames > 0 || health.oversizeFrames > 0 || health.droppedFrames > 0 ||
            sessionDropped > 0 || (health.native?.packetErrors ?: 0L) > 0L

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
        const val BUFFER_FRAME_LIMIT = 300
        const val BUFFER_BYTE_LIMIT = 32L * 1024L * 1024L
        const val STALL_NS = 6_000_000_000L
        const val PROBE_MAX_BYTES = 8 * 1024 * 1024
        const val PROBE_MAX_UNITS = 150
    }
}

private const val CAPTURE_FPS = 30

internal fun captureStreamConfig() =
    SessionConfig(width = 1920, height = 1080, fps = CAPTURE_FPS, fallbackWidth = 1920, fallbackHeight = 1080)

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
