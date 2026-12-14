package ai.datra.trinetcapture

import android.app.Application
import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import com.panoculon.trinet.sdk.device.DeviceDiscovery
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

enum class CapturePhase { IDLE, STARTING, RECORDING, SAVING }

data class CameraStatus(
    val id: String,
    val label: String,
    val detail: String,
)

data class CaptureUi(
    val phase: CapturePhase = CapturePhase.IDLE,
    val connected: Int = 0,
    val cameras: List<CameraStatus> = emptyList(),
    val message: String? = null,
    val takes: List<File> = emptyList(),
    val exporting: Boolean = false,
)

class CaptureViewModel(application: Application) : AndroidViewModel(application) {
    private val context: Context = application
    private val usb = checkNotNull(context.getSystemService(UsbManager::class.java))
    private val root = File(context.filesDir, "recordings")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operation = Mutex()
    private val mutableUi = MutableStateFlow(CaptureUi())
    val ui: StateFlow<CaptureUi> = mutableUi.asStateFlow()
    private var activeTake: Take? = null
    private var startup: Job? = null

    init {
        scope.launch {
            val saved = root.listFiles().orEmpty().filter { File(it, "session.json").isFile }
            mutableUi.update { it.copy(takes = (it.takes + saved).distinct().sortedByDescending(File::getName)) }
            while (true) {
                val connected = cameras()
                mutableUi.update { state ->
                    state.copy(
                        connected = connected.size,
                        cameras = if (state.phase == CapturePhase.IDLE) {
                            connected.mapIndexed { index, device ->
                                Log.d("USB PERMISSION", usb.hasPermission(device).toString())
                                CameraStatus(device.deviceName, "Camera ${index + 1}",
                                    if (usb.hasPermission(device)) "USB access granted" else "Connected")
                            }
                        } else {
                            state.cameras
                        },
                    )
                }
                operation.withLock {
                    activeTake?.cameras?.forEach { camera ->
                        val now = SystemClock.elapsedRealtime()
                        val lastFrame = camera.lastFrameMs.get()
                        when {
                            connected.none { it.deviceName == camera.usbName } ->
                                camera.noteProblem("USB disconnected")
                            lastFrame != 0L && now - lastFrame >= 6000L ->
                                camera.noteProblem("Video stalled during recording")
                        }
                    }
                }
                delay(1000)
            }
        }
    }

    fun permissionDenied() = message("Allow camera access to use the USB cameras.")

    fun start() {
        if (mutableUi.value.phase != CapturePhase.IDLE) return
        mutableUi.update { it.copy(phase = CapturePhase.STARTING, message = "Opening USB cameras…") }
        startup = scope.launch {
            operation.withLock {
                var take: Take? = null
                try {
                    val attached = cameras()
                    check(attached.isNotEmpty()) { "Connect a Trinet in USB webcam mode." }
                    mutableUi.update { state ->
                        state.copy(cameras = attached.mapIndexed { index, device ->
                            CameraStatus(device.deviceName, "Camera ${index + 1}", "Waiting for USB permission")
                        })
                    }

                    // Android USB permission prompts are handled one at a time.
                    for (device in attached) {
                        val allowed = withTimeoutOrNull(45_000L) {
                            DeviceDiscovery.requestPermission(context, device)
                        } == true
                        check(allowed) { "USB access was not granted for ${device.deviceName}." }
                    }

                    val requestedAt = Instant.now()
                    val sessionName = "session_${SESSION_TIME.format(requestedAt)}"
                    val folder = File(root, sessionName)
                    check(!folder.exists() && folder.mkdirs()) { "Unable to create the recording folder." }
                    val newTake = Take(folder, requestedAt)
                    take = newTake
                    for ((index, usbDevice) in attached.withIndex()) {
                        val label = "Camera ${index + 1}"
                        val cameraFolder = File(folder, "camera_${index + 1}")
                        check(cameraFolder.mkdir()) { "Unable to create ${cameraFolder.name}." }
                        val device = TrinetDevice(usbDevice, usb)
                        try {
                            val session = device.open(
                                SessionConfig(width = 1920, height = 1080, fps = CAPTURE_FPS),
                            )
                            newTake.cameras += CameraCapture(
                                usbName = usbDevice.deviceName,
                                label = label,
                                device = device,
                                session = session,
                                folder = cameraFolder,
                                probeEnabled = attached.size == 1,
                            )
                        } catch (error: Throwable) {
                            runCatching { device.close() }
                            throw error
                        }
                    }

                    coroutineScope {
                        newTake.cameras.map { camera ->
                            async { startCamera(camera) }
                        }.awaitAll()
                    }
                    val allStreaming = withTimeoutOrNull(8000L) {
                        while (newTake.cameras.any { it.lastFrameMs.get() == 0L && it.problem == null }) {
                            delay(100)
                        }
                        newTake.cameras.all { it.lastFrameMs.get() != 0L && it.problem == null }
                    } == true
                    check(allStreaming) { "One or more cameras did not deliver a recordable H.264 keyframe. Check the camera and USB connection." }
                    activeTake = newTake
                    mutableUi.update {
                        it.copy(phase = CapturePhase.RECORDING, message = "Recording ${newTake.cameras.size} cameras")
                    }
                } catch (error: Exception) {
                    val incomplete = withContext(NonCancellable) {
                        take?.let { finalizeTake(it, reason(error)) }
                    }
                    mutableUi.update {
                        it.copy(
                            phase = CapturePhase.IDLE,
                            message = reason(error),
                            takes = (listOfNotNull(incomplete) + it.takes).distinct(),
                        )
                    }
                    if (error is CancellationException) throw error
                }
            }
        }
    }

    private fun startCamera(camera: CameraCapture) {
        updateCamera(camera, "Starting stream")
        val generationCode = camera.device.getGeneration()
        val generation = TrinetGeneration.fromCode(generationCode)
        camera.expectsAudio = generation.hasAudio
        val firmware = camera.device.getFirmwareVersion()
        camera.firmware = firmware
        val calibration = camera.device.getCalibrationBlob()
        check(camera.session.start()) { "${camera.label} could not start its H.264 stream." }
        val info = camera.device.info
        val recorder = TrinetRecorder(
            rootDir = camera.folder,
            width = camera.session.negotiatedWidth,
            height = camera.session.negotiatedHeight,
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
        val handle = recorder.start()
        camera.handle = handle
        camera.collector = scope.launch {
            val recorderState = launch {
                handle.state.collect { state ->
                    if (state is RecordingState.Failed) camera.noteProblem(reason(state.error))
                }
            }
            val streamHealth = launch {
                camera.session.health.collect { health ->
                    Log.d("TrinetStream", "${camera.label} (${camera.serial}) $health")
                }
            }
            try {
                camera.session.frames.collect { frame ->
                    camera.observeAccessUnit(frame.annexB)
                    val accessUnit = camera.videoFilter.forRecording(frame.annexB) ?: return@collect
                    val previous = handle.state.value as? RecordingState.Active ?: return@collect
                    recorder.submitAccessUnit(accessUnit, frame.ptsUs)
                    val state = handle.state.value as? RecordingState.Active ?: return@collect
                    if (state.rejectedFrames > previous.rejectedFrames) camera.videoFilter.rejectUnit()
                    if (state.frameCount == previous.frameCount) return@collect
                    val receivedAt = SystemClock.elapsedRealtime()
                    if (camera.lastFrameMs.getAndSet(receivedAt) == 0L) {
                        camera.firstHostFrameNs.set(SystemClock.elapsedRealtimeNanos())
                        updateCamera(camera, "${camera.session.negotiatedWidth}×${camera.session.negotiatedHeight} streaming")
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                camera.noteProblem(reason(error))
            } finally {
                recorderState.cancel()
                streamHealth.cancel()
            }
        }
    }

    fun stop() {
        if (mutableUi.value.phase != CapturePhase.RECORDING) return
        mutableUi.update { it.copy(phase = CapturePhase.SAVING, message = "Finalizing recordings…") }
        scope.launch { operation.withLock { stopActiveTake() } }
    }

    private suspend fun stopActiveTake() {
        val take = activeTake ?: return
        activeTake = null
        val saved = finalizeTake(take)
        val problem = take.cameras.any { it.problem != null }
        mutableUi.update {
            it.copy(
                phase = CapturePhase.IDLE,
                message = when {
                    saved == null -> "Session manifest could not be saved. Camera files may still exist."
                    problem -> "Saved a take that needs review. See session.json."
                    else -> "Saved ${take.cameras.size} camera recordings."
                },
                takes = (listOfNotNull(saved) + it.takes).distinct(),
            )
        }
    }

    private suspend fun finalizeTake(take: Take, setupProblem: String? = null): File? {
        take.cameras.forEach { it.collector?.cancel() }
        val summaries = coroutineScope {
            take.cameras.map { camera ->
                async {
                    camera.collector?.cancelAndJoin()
                    val handle = camera.handle
                    val health = camera.session.health.value
                    val sessionDropped = camera.session.droppedFrames
                    try {
                        handle?.stop()
                    } catch (error: Exception) {
                        camera.noteProblem(reason(error))
                    } finally {
                        runCatching { camera.session.close() }
                        runCatching { camera.device.close() }
                    }
                    val stopped = handle?.state?.value as? RecordingState.Stopped
                    if (camera.videoFilter.incompleteUnits > 0) {
                        camera.noteProblem("Incomplete H.264 frames were skipped. Video and sensor data may have gaps.")
                    }
                    val tracks = handle?.videoFile?.let(::mediaTracks)
                    val probeFile = camera.saveProbe()
                    val timing = handle?.takeIf { stopped != null }?.let { checkTiming(camera, it) }
                    if (handle == null || stopped == null || stopped.frameCount == 0L) {
                        camera.noteProblem("No usable video frames finalized")
                    } else if (stopped.sampleCount == 0L) {
                        camera.noteProblem("No IMU samples in the recording")
                    } else if (listOf(handle.imuFile, handle.vtsFile, handle.metaFile).any { it.length() == 0L }) {
                        camera.noteProblem("One or more recording sidecars are missing")
                    } else if (tracks?.video != true) {
                        camera.noteProblem("MP4 has no readable video track")
                    } else if (camera.expectsAudio && !tracks.audio) {
                        camera.noteProblem("This camera normally provides audio, but the AAC track is missing")
                    }
                    if (health.corruptFrames > 0 || health.oversizeFrames > 0 || sessionDropped > 0 ||
                        (health.native?.packetErrors ?: 0L) > 0L
                    ) {
                        camera.noteProblem("The SDK reported corrupt, dropped, or oversize data")
                    }
                    JSONObject().apply {
                        put("camera", camera.folder.name)
                        put("serial", camera.serial ?: JSONObject.NULL)
                        put("usb_name", camera.usbName)
                        put("camera_firmware", camera.firmware ?: JSONObject.NULL)
                        put("recording_folder", handle?.folder?.relativeTo(take.folder)?.path ?: JSONObject.NULL)
                        put("first_host_frame_elapsed_ns", camera.firstHostFrameNs.get().takeIf { it != 0L } ?: JSONObject.NULL)
                        put("video_frames", stopped?.frameCount ?: 0L)
                        put("imu_samples", stopped?.sampleCount ?: 0L)
                        put("audio_track", tracks?.audio ?: JSONObject.NULL)
                        put("requested_fps", CAPTURE_FPS)
                        put("input_access_units", camera.accessUnits)
                        put("incomplete_h264_units", camera.videoFilter.incompleteUnits)
                        put("h264_frames_skipped_until_keyframe", camera.videoFilter.skippedFrames)
                        put("raw_h264_prefix", probeFile?.relativeTo(take.folder)?.path ?: JSONObject.NULL)
                        put("raw_h264_access_units", camera.probeUnits)
                        put("stream_health", healthReport(health, sessionDropped))
                        put("timing", timing ?: JSONObject.NULL)
                        put("error", camera.problem ?: JSONObject.NULL)
                    }
                }
            }.awaitAll()
        }
        val manifest = JSONObject().apply {
            put("requested_at_utc", take.started.toString())
            put("finalized_at_utc", Instant.now().toString())
            put("hardware_sync_verified", false)
            put("setup_error", setupProblem ?: JSONObject.NULL)
            put("cameras", JSONArray(summaries))
        }
        return try {
            File(take.folder, "session.json").writeText(manifest.toString(2))
            take.folder
        } catch (_: Exception) {
            null
        }
    }

    fun export(take: File, destination: Uri) {
        if (mutableUi.value.exporting) return
        mutableUi.update { it.copy(exporting = true, message = "Exporting ${take.name}…") }
        scope.launch {
            try {
                val output = checkNotNull(context.contentResolver.openOutputStream(destination, "wt"))
                ZipOutputStream(output.buffered()).use { zip ->
                    zip.setLevel(Deflater.NO_COMPRESSION)
                    for (file in take.walkTopDown().filter { it.isFile }) {
                        zip.putNextEntry(ZipEntry("${take.name}/${file.relativeTo(take).invariantSeparatorsPath}"))
                        file.inputStream().buffered().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
                message("Take exported.")
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                message("Export failed. ${reason(error)}")
            } finally {
                mutableUi.update { it.copy(exporting = false) }
            }
        }
    }

    private data class MediaTracks(val video: Boolean, val audio: Boolean)

    private fun checkTiming(camera: CameraCapture, handle: RecordingHandle): JSONObject? = try {
        val frames = VtsFileReader(handle.vtsFile).use { reader ->
            measureTiming(reader.entryCount) { reader.entryAt(it).sofTimestampNs }
        }
        val imu = ImuFileReader(handle.imuFile).use { reader ->
            measureTiming(reader.sampleCount) { reader.sampleAt(it).timestampNs }
        }
        if (frames.count == 0 || imu.count == 0 || frames.invalid > 0 || imu.invalid > 0 ||
            frames.backwards > 0 || imu.backwards > 0 || frames.gaps > 0 || imu.gaps > 0
        ) {
            camera.noteProblem("Video or IMU timestamps contain gaps or invalid values")
        }
        JSONObject().apply {
            put("gap_threshold_ms", GAP_NS / 1_000_000L)
            put("frames", frames.report())
            put("imu", imu.report())
        }
    } catch (error: Exception) {
        camera.noteProblem("Could not read the timestamp sidecars. ${reason(error)}")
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

    private fun cameras(): List<UsbDevice> =
        DeviceDiscovery.connectedDevices(context).sortedBy { it.deviceName }

    private fun updateCamera(camera: CameraCapture, detail: String) {
        mutableUi.update { state ->
            state.copy(cameras = state.cameras.map {
                if (it.id == camera.usbName) it.copy(detail = detail) else it
            })
        }
    }

    private fun message(text: String) = mutableUi.update { it.copy(message = text) }
    private fun reason(error: Throwable): String = error.message ?: error.javaClass.simpleName

    override fun onCleared() {
        scope.launch {
            try {
                startup?.cancelAndJoin()
                operation.withLock { stopActiveTake() }
            } finally {
                scope.cancel()
            }
        }
        super.onCleared()
    }

    private data class Take(
        val folder: File,
        val started: Instant,
        val cameras: MutableList<CameraCapture> = mutableListOf(),
    )

    private inner class CameraCapture(
        val usbName: String,
        val label: String,
        val device: TrinetDevice,
        val session: TrinetSession,
        val folder: File,
        probeEnabled: Boolean,
    ) {
        val serial = device.info.serial
        val lastFrameMs = AtomicLong()
        val firstHostFrameNs = AtomicLong()
        var expectsAudio = false
        var firmware: String? = null
        val videoFilter = H264RecordingFilter()
        var handle: RecordingHandle? = null
        var collector: Job? = null
        var accessUnits = 0L
            private set
        var probeUnits = 0
            private set
        private val probe = if (probeEnabled) ByteArrayOutputStream() else null
        private var probeFull = false
        @Volatile var problem: String? = null
            private set

        fun observeAccessUnit(annexB: ByteArray) {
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

        fun saveProbe(): File? {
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

        @Synchronized fun noteProblem(detail: String) {
            if (problem != null) return
            problem = detail
            updateCamera(this, detail)
        }
    }

    private companion object {
        const val CAPTURE_FPS = 30
        const val PROBE_MAX_BYTES = 8 * 1024 * 1024
        const val PROBE_MAX_UNITS = 150
        val SESSION_TIME: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss_SSS'Z'").withZone(ZoneOffset.UTC)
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
