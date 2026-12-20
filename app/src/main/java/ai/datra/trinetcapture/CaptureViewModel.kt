package ai.datra.trinetcapture

import android.app.Application
import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.AtomicFile
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import com.panoculon.trinet.sdk.device.DeviceDiscovery
import com.panoculon.trinet.sdk.device.TrinetDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.ZipOutputStream

enum class CapturePhase { IDLE, STARTING, ASSIGNING, RECORDING, SAVING }

data class CameraStatus(
    val id: String,
    val label: String,
    val detail: String,
    val warnings: List<String> = emptyList(),
)

data class CaptureUi(
    val phase: CapturePhase = CapturePhase.IDLE,
    val connected: Int = 0,
    val cameras: List<CameraStatus> = emptyList(),
    val message: String? = null,
    val takes: List<File> = emptyList(),
    val exporting: Boolean = false,
    val preview: CameraPreview? = null,
)

class CaptureViewModel(application: Application) : AndroidViewModel(application) {
    private val context: Context = application
    private val usb = checkNotNull(context.getSystemService(UsbManager::class.java))
    private val vibrator = context.getSystemService(Vibrator::class.java)
    private val root = File(context.filesDir, "recordings")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operation = Mutex()
    private val mutableUi = MutableStateFlow(CaptureUi())
    val ui: StateFlow<CaptureUi> = mutableUi.asStateFlow()
    private var activeTake: Take? = null
    private var startup: Job? = null
    private var lastWarningVibrationMs: Long? = null
    @Volatile private var previewResult: CompletableDeferred<Map<Int, CameraRole>?>? = null

    init {
        scope.launch {
            val saved = root.listFiles().orEmpty().filter(::recoverSavedTake)
            mutableUi.update { it.copy(takes = (it.takes + saved).distinct().sortedByDescending(File::getName)) }
            while (true) {
                val connected = cameras()
                mutableUi.update { state ->
                    state.copy(
                        connected = connected.size,
                        cameras = if (state.phase == CapturePhase.IDLE) {
                            connected.mapIndexed { index, device ->
                                CameraStatus(
                                    device.deviceName, "Camera ${index + 1}",
                                    if (usb.hasPermission(device)) "USB access granted" else "Connected",
                                )
                            }
                        } else {
                            state.cameras
                        },
                    )
                }
                delay(1000)
            }
        }
    }

    fun permissionDenied() = message("Allow camera access to use the USB cameras.")

    fun start() {
        if (mutableUi.value.phase != CapturePhase.IDLE) return
        mutableUi.update { it.copy(phase = CapturePhase.STARTING, message = "Opening USB cameras\u2026") }
        startup = scope.launch {
            operation.withLock {
                var take: Take? = null
                try {
                    val attached = cameras()
                    check(attached.isNotEmpty()) { "Connect a Trinet in USB webcam mode." }
                    check(attached.size <= CameraWorker.CAMERA_COUNT) { "Connect up to ${CameraWorker.CAMERA_COUNT} Trinet cameras." }
                    mutableUi.update { state ->
                        state.copy(cameras = attached.mapIndexed { index, device ->
                            CameraStatus(device.deviceName, "Camera ${index + 1}", "Waiting for USB permission")
                        })
                    }

                    // Android displays USB permission prompts one at a time.
                    for (device in attached) {
                        val allowed = withTimeoutOrNull(45_000L) {
                            DeviceDiscovery.requestPermission(context, device)
                        } == true
                        check(allowed) { "USB access was not granted for ${device.deviceName}." }
                    }

                    val roles = assignCameraRoles(attached)
                    if (roles == null) {
                        mutableUi.update { it.copy(phase = CapturePhase.IDLE) }
                        return@withLock
                    }
                    check(cameras().map { it.deviceName } == attached.map { it.deviceName }) {
                        "The connected cameras changed. Open preview again to assign their positions."
                    }
                    mutableUi.update { state ->
                        state.copy(
                            message = "Opening USB cameras…",
                            cameras = state.cameras.mapIndexed { index, camera ->
                                camera.copy(label = roles.getValue(index).label, detail = "Opening camera")
                            },
                        )
                    }
                    val requestedAt = Instant.now()
                    val folder = File(root, "session_${SESSION_TIME.format(requestedAt)}")
                    check(!folder.exists() && folder.mkdirs()) { "Unable to create the recording folder." }
                    val newTake = Take(folder, requestedAt)
                    take = newTake
                    val candidates = Channel<Pair<Int, Long>>(Channel.UNLIMITED)
                    for ((index, device) in attached.withIndex()) {
                        val role = roles.getValue(index)
                        val cameraFolder = File(folder, role.folderName)
                        check(cameraFolder.mkdir()) { "Unable to create ${cameraFolder.name}." }
                        val usbName = device.deviceName
                        newTake.cameras += CameraWorker(
                            context, index, usbName, cameraFolder, role.label,
                            onStatus = { detail -> updateCamera(usbName) { it.copy(detail = detail) } },
                            onWarning = { warning -> warnCamera(usbName, warning) },
                            onCandidate = { timestamp -> candidates.trySend(index to timestamp) },
                            onFailure = { error -> candidates.close(error) },
                        )
                    }

                    try {
                        val firstFrames = coroutineScope {
                            newTake.cameras.map { camera ->
                                async {
                                    withTimeoutOrNull(START_TIMEOUT_MS) {
                                        camera.start(probe = attached.size == 1)
                                    } ?: error("${camera.label} did not deliver video before the startup timeout.")
                                }
                            }.awaitAll()
                        }
                        val baseCamera = firstFrames.indices.maxBy { firstFrames[it] }
                        val deadlineNs = SystemClock.elapsedRealtimeNanos() + WARMUP_MS * 1_000_000L
                        newTake.warmupDeadlineNs = deadlineNs
                        newTake.cameras.forEach { it.arm(deadlineNs) }
                        mutableUi.update {
                            it.copy(message = "All cameras receiving video. Warming up for 5 seconds…")
                        }
                        val match = awaitStartMatch(candidates, newTake, baseCamera, deadlineNs)
                        newTake.startMatch = match
                        val actualStarts = withTimeoutOrNull(START_TIMEOUT_MS) {
                            coroutineScope {
                                newTake.cameras.mapIndexed { index, camera ->
                                    async { camera.commit(match.timestamps[index]) }
                                }.awaitAll()
                            }
                        } ?: error("Timed out saving the matched starting frames.")
                        check(actualStarts == match.timestamps) { "A recorder did not start on its matched frame." }
                        newTake.startedHostNs = match.timestamps[match.baseCamera]
                    } finally {
                        candidates.cancel()
                    }
                    activeTake = newTake
                    val match = checkNotNull(newTake.startMatch)
                    val cameraCount = newTake.cameras.size
                    val countLabel = if (cameraCount == 1) "1 camera" else "$cameraCount cameras"
                    val detail = if (match.skewNs > TARGET_START_SKEW_NS) {
                        val skewMs = (match.skewNs + 999_999L) / 1_000_000L
                        "Recording $countLabel. Starting frames are up to $skewMs ms apart."
                    } else {
                        "Recording $countLabel"
                    }
                    mutableUi.update { it.copy(phase = CapturePhase.RECORDING, message = detail) }
                } catch (error: Exception) {
                    val detail = reason(error)
                    if (take != null && error !is CancellationException) vibrateForWarning()
                    val incomplete = withContext(NonCancellable) {
                        take?.let { finalizeTake(it, detail) }
                    }
                    mutableUi.update {
                        it.copy(
                            phase = CapturePhase.IDLE,
                            message = if (incomplete != null) "$detail Export the incomplete take for diagnostics." else detail,
                            takes = (listOfNotNull(incomplete) + it.takes).distinct(),
                        )
                    }
                    if (error is CancellationException) throw error
                }
            }
        }
    }

    private suspend fun assignCameraRoles(devices: List<UsbDevice>): Map<Int, CameraRole>? = coroutineScope {
        val result = CompletableDeferred<Map<Int, CameraRole>?>()
        previewResult = result
        mutableUi.update {
            it.copy(phase = CapturePhase.ASSIGNING, message = null, preview = CameraPreview(devices.size))
        }
        val viewing = launch {
            mutableUi.map { it.preview?.selectedIndex }.distinctUntilChanged().collectLatest { index ->
                if (index == null) return@collectLatest
                try {
                    TrinetDevice(devices[index], usb).use { device ->
                        val stream = device.open(captureStreamConfig())
                        check(stream.start()) { "Could not start the camera preview." }
                        check(withTimeoutOrNull(START_TIMEOUT_MS) { stream.frames.first() } != null) {
                            "The camera did not send video for preview."
                        }
                        updatePreview(index) { it.copy(stream = stream) }
                        awaitCancellation()
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    updatePreview(index) { it.copy(stream = null, error = reason(error)) }
                }
            }
        }
        try {
            result.await()
        } finally {
            previewResult = null
            mutableUi.update { it.copy(phase = CapturePhase.STARTING, preview = null) }
            withContext(NonCancellable) { viewing.cancelAndJoin() }
        }
    }

    fun selectPreview(index: Int) {
        mutableUi.update { state ->
            val preview = state.preview ?: return@update state
            if (index !in 0 until preview.cameraCount || index == preview.selectedIndex) return@update state
            state.copy(preview = preview.copy(selectedIndex = index, stream = null, error = null))
        }
    }

    fun setPreviewRole(role: CameraRole) {
        mutableUi.update { state ->
            val preview = state.preview ?: return@update state
            if (preview.stream == null) return@update state
            val roles = preview.roles.filterValues { it != role } + (preview.selectedIndex to role)
            state.copy(preview = preview.copy(roles = roles))
        }
    }

    fun confirmPreview() {
        val preview = mutableUi.value.preview ?: return
        if (preview.roles.size == preview.cameraCount) previewResult?.complete(preview.roles)
    }

    fun cancelPreview() {
        previewResult?.complete(null)
    }

    private fun updatePreview(index: Int, change: (CameraPreview) -> CameraPreview) {
        mutableUi.update { state ->
            val preview = state.preview ?: return@update state
            if (preview.selectedIndex == index) state.copy(preview = change(preview)) else state
        }
    }

    private suspend fun awaitStartMatch(
        candidates: Channel<Pair<Int, Long>>,
        take: Take,
        baseCamera: Int,
        warmupEndNs: Long,
    ): StartFrameMatch {
        val timestamps = List(take.cameras.size) { mutableListOf<Long>() }
        var searchEndNs = warmupEndNs + ALIGN_TIMEOUT_MS * 1_000_000L
        var best: StartFrameMatch? = null
        try {
            while (true) {
                val remainingNs = searchEndNs - SystemClock.elapsedRealtimeNanos()
                if (remainingNs <= 0L) break
                val (camera, timestamp) = withTimeoutOrNull((remainingNs + 999_999L) / 1_000_000L) {
                    candidates.receive()
                } ?: break
                if (timestamp < warmupEndNs) continue
                if (timestamps.all { it.isEmpty() }) {
                    mutableUi.update { it.copy(message = "Finding the closest starting keyframes…") }
                }
                timestamps[camera].add(timestamp)
                val match = matchStartFrames(timestamps, baseCamera) ?: continue
                if (match.skewNs == 0L) return match
                if (best == null) {
                    // Once every camera has a usable start, allow one more typical GOP
                    // to find a closer set without holding up recording indefinitely.
                    val settleEndNs = SystemClock.elapsedRealtimeNanos() + MATCH_SETTLE_MS * 1_000_000L
                    searchEndNs = minOf(searchEndNs, settleEndNs)
                }
                best = match
            }
        } finally {
            take.startCandidateCounts = timestamps.map { it.size }
        }
        return best ?: error(
            "No recordable starting keyframe from " +
                take.cameras.filterIndexed { index, _ -> timestamps[index].isEmpty() }.joinToString { it.label } +
                " after the warm-up.",
        )
    }

    fun stop() {
        if (mutableUi.value.phase != CapturePhase.RECORDING) return
        val stopHostNs = SystemClock.elapsedRealtimeNanos()
        mutableUi.update { it.copy(phase = CapturePhase.SAVING, message = "Finalizing recordings\u2026") }
        scope.launch { operation.withLock { stopActiveTake(stopHostNs) } }
    }

    private suspend fun stopActiveTake(stopHostNs: Long = SystemClock.elapsedRealtimeNanos()) {
        val take = activeTake ?: return
        activeTake = null
        val saved = finalizeTake(take, stopHostNs = stopHostNs)
        val problem = take.cameras.any { it.problem != null }
        if (saved == null || take.trimFailed) vibrateForWarning()
        mutableUi.update {
            it.copy(
                phase = CapturePhase.IDLE,
                message = when {
                    saved == null -> "Session manifest could not be saved. Camera files may still exist."
                    take.trimFailed -> "Saved original recordings. Start trimming failed. See session.json."
                    problem || it.cameras.any { camera -> camera.warnings.isNotEmpty() } ->
                        "Saved a take that needs review. See session.json."
                    else -> "Saved ${take.cameras.size} camera recordings."
                },
                takes = (listOfNotNull(saved) + it.takes).distinct(),
            )
        }
    }

    private suspend fun finalizeTake(
        take: Take,
        setupProblem: String? = null,
        stopHostNs: Long? = null,
    ): File? {
        val summaries = coroutineScope {
            take.cameras.map { camera ->
                async {
                    val summary = try {
                        withTimeoutOrNull(STOP_TIMEOUT_MS) { camera.stop() }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        camera.fail(reason(error))
                        null
                    } finally {
                        camera.close()
                    }
                    val workerError = summary?.optString("error").orEmpty()
                    if (workerError.isNotEmpty() && workerError != "null") camera.fail(workerError)
                    if (summary == null && camera.problem == null) camera.fail("The capture process did not return a recording report.")
                    (summary ?: JSONObject()).apply {
                        put("camera", camera.folder.name)
                        put("usb_name", camera.usbName)
                        if (isNull("error")) put("error", camera.problem ?: JSONObject.NULL)
                    }
                }
            }.awaitAll()
        }
        val cutoffNs = take.startMatch?.timestamps?.maxOrNull()?.takeIf {
            setupProblem == null && take.startedHostNs != null && take.cameras.size > 1
        }
        val trimReport = cutoffNs?.let {
            JSONObject()
                .put("common_start_host_elapsed_ns", it)
                .put("selection", "minimum_spread_around_latest_start")
                .put("status", "pending")
        }
        val trimmed = cutoffNs?.let { cutoff ->
            // A power loss during trimming can leave a recoverable original take.
            val originalManifest = takeManifest(take, summaries, setupProblem, stopHostNs, trimReport)
            if (!writeManifest(take.folder, originalManifest)) return null
            mutableUi.update { it.copy(message = "Trimming videos to the shared start…") }
            try {
                TakeStartTrimmer(context).trim(take.folder, summaries, cutoff).also { result ->
                    trimReport?.put("status", "completed")
                    trimReport?.put("output_first_frame_spread_ns", result.firstFrameSpreadNs)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // A failed filesystem rollback leaves the pending manifest for startup recovery.
                if (error is StartTrimRecoveryException) {
                    Log.w("TrinetStream", "Start trimming could not restore the original folders", error)
                    return null
                }
                take.trimFailed = true
                trimReport?.put("status", "failed")
                trimReport?.put("error", reason(error))
                null
            }
        }
        val manifest = takeManifest(take, trimmed?.cameras ?: summaries, setupProblem, stopHostNs, trimReport)
        if (!writeManifest(take.folder, manifest)) {
            runCatching { trimmed?.files?.rollback() }.onFailure {
                Log.w("TrinetStream", "Could not restore the original folders after a manifest failure", it)
            }
            return null
        }
        runCatching { trimmed?.files?.discard() }.onFailure {
            Log.w("TrinetStream", "Could not remove temporary start-trim files", it)
        }
        take.folder.walkTopDown().filter { it.name == ALIGNMENT_CALIBRATION_FILE }.forEach { it.delete() }
        return take.folder
    }

    private fun takeManifest(
        take: Take,
        cameras: List<JSONObject>,
        setupProblem: String?,
        stopHostNs: Long?,
        trimReport: JSONObject?,
    ): JSONObject = JSONObject().apply {
        put("requested_at_utc", take.requestedAt.toString())
        put("finalized_at_utc", Instant.now().toString())
        put("shared_start_host_elapsed_ns", take.startedHostNs ?: JSONObject.NULL)
        put("shared_stop_host_elapsed_ns", stopHostNs ?: JSONObject.NULL)
        put("warmup_end_host_elapsed_ns", take.warmupDeadlineNs ?: JSONObject.NULL)
        put("start_keyframe_candidates", take.startCandidateCounts?.let(::JSONArray) ?: JSONObject.NULL)
        put("start_alignment", take.startMatch?.let { match ->
            JSONObject().apply {
                put("clock", "host_elapsed_realtime")
                put("base_camera", take.cameras[match.baseCamera].folder.name)
                put("target_skew_ns", TARGET_START_SKEW_NS)
                put("matched_skew_ns", match.skewNs)
                put("within_target", match.skewNs <= TARGET_START_SKEW_NS)
                put("offsets_from_base_ns", JSONArray(match.timestamps.map { it - match.timestamps[match.baseCamera] }))
                put("first_frames_host_elapsed_ns", JSONArray(match.timestamps))
                put("confirmed", take.startedHostNs != null)
            }
        } ?: JSONObject.NULL)
        put("start_postprocessing", trimReport ?: JSONObject.NULL)
        put("hardware_sync_verified", false)
        put("setup_error", setupProblem ?: JSONObject.NULL)
        put("cameras", JSONArray(cameras))
    }

    private fun writeManifest(folder: File, manifest: JSONObject): Boolean {
        val atomicManifest = AtomicFile(File(folder, "session.json"))
        val contents = manifest.toString(2).toByteArray(Charsets.UTF_8)
        try {
            val output = atomicManifest.startWrite()
            try {
                output.write(contents)
                atomicManifest.finishWrite(output)
            } catch (error: Exception) {
                atomicManifest.failWrite(output)
                throw error
            }
            check(atomicManifest.readFully().contentEquals(contents)) { "Could not verify the saved session manifest." }
        } catch (error: Exception) {
            Log.w("TrinetStream", "Could not save the session manifest", error)
            return false
        }
        return true
    }

    private fun recoverSavedTake(folder: File): Boolean {
        val manifestFile = File(folder, "session.json")
        if (!manifestFile.isFile) return false
        return try {
            val manifest = JSONObject(manifestFile.readText())
            val report = manifest.optJSONObject("start_postprocessing")
            val files = StartTrimFiles(folder)
            if (report?.optString("status") == "pending") {
                files.rollback()
                report.put("status", "interrupted")
                report.put("error", "Trimming was interrupted. The original recordings were restored.")
                writeManifest(folder, manifest)
            } else {
                files.discard()
                true
            }
        } catch (error: Exception) {
            Log.w("TrinetStream", "Could not recover ${folder.name}", error)
            false
        }
    }

    fun export(take: File, destination: Uri) {
        if (mutableUi.value.exporting) return
        mutableUi.update { it.copy(exporting = true, message = "Exporting ${take.name}…") }
        scope.launch {
            try {
                val output = checkNotNull(context.contentResolver.openOutputStream(destination, "wt"))
                ZipOutputStream(output.buffered()).use { zip ->
                    writeTakeZip(take, zip)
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

    private fun cameras(): List<UsbDevice> =
        DeviceDiscovery.connectedDevices(context).sortedBy { it.deviceName }

    private fun updateCamera(usbName: String, change: (CameraStatus) -> CameraStatus) {
        mutableUi.update { state ->
            state.copy(cameras = state.cameras.map {
                if (it.id == usbName) change(it) else it
            })
        }
    }

    private fun warnCamera(usbName: String, warning: String) {
        val previous = mutableUi.getAndUpdate { state ->
            if (state.phase == CapturePhase.IDLE) return@getAndUpdate state
            state.copy(cameras = state.cameras.map { camera ->
                if (camera.id == usbName && warning !in camera.warnings) {
                    camera.copy(warnings = camera.warnings + warning)
                } else {
                    camera
                }
            })
        }
        if (previous.phase != CapturePhase.IDLE &&
            previous.cameras.any { it.id == usbName && warning !in it.warnings }
        ) {
            vibrateForWarning()
        }
    }

    @Synchronized
    private fun vibrateForWarning() {
        val device = vibrator ?: return
        if (!device.hasVibrator()) return
        val now = SystemClock.elapsedRealtime()
        if (lastWarningVibrationMs?.let { now - it < WARNING_VIBRATION_COOLDOWN_MS } == true) return
        lastWarningVibrationMs = now
        runCatching { device.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 150, 100, 150), -1)) }
            .onFailure { Log.w("TrinetStream", "Could not play recording warning vibration", it) }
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
        val requestedAt: Instant,
        val cameras: MutableList<CameraWorker> = mutableListOf(),
        var startedHostNs: Long? = null,
        var warmupDeadlineNs: Long? = null,
        var startMatch: StartFrameMatch? = null,
        var startCandidateCounts: List<Int>? = null,
        var trimFailed: Boolean = false,
    )

    private companion object {
        const val WARMUP_MS = 5_000L
        const val ALIGN_TIMEOUT_MS = 8_000L
        const val MATCH_SETTLE_MS = 1_500L
        const val START_TIMEOUT_MS = 18_000L
        const val STOP_TIMEOUT_MS = 12_000L
        const val WARNING_VIBRATION_COOLDOWN_MS = 1_200L
        val SESSION_TIME: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss_SSS'Z'").withZone(ZoneOffset.UTC)
    }
}
