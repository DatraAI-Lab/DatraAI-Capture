package ai.datra.trinetcapture

import android.app.Application
import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import com.panoculon.trinet.sdk.device.DeviceDiscovery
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

                    val requestedAt = Instant.now()
                    val folder = File(root, "session_${SESSION_TIME.format(requestedAt)}")
                    check(!folder.exists() && folder.mkdirs()) { "Unable to create the recording folder." }
                    val newTake = Take(folder, requestedAt)
                    take = newTake
                    for ((index, device) in attached.withIndex()) {
                        val cameraFolder = File(folder, "camera_${index + 1}")
                        check(cameraFolder.mkdir()) { "Unable to create ${cameraFolder.name}." }
                        val usbName = device.deviceName
                        newTake.cameras += CameraWorker(context, index, usbName, cameraFolder) { detail ->
                            updateCamera(usbName, detail)
                        }
                    }

                    coroutineScope {
                        newTake.cameras.map { camera ->
                            async {
                                val ready = withTimeoutOrNull(START_TIMEOUT_MS) {
                                    camera.start(probe = attached.size == 1)
                                    true
                                } == true
                                if (!ready) {
                                    val detail = "Timed out waiting for the first recordable H.264 frame."
                                    camera.fail(detail)
                                    error("${camera.label} — $detail")
                                }
                            }
                        }.awaitAll()
                    }
                    newTake.cameras.firstOrNull { it.problem != null }?.let { camera ->
                        error("${camera.label} — ${camera.problem}")
                    }
                    newTake.startedHostNs = SystemClock.elapsedRealtimeNanos()
                    activeTake = newTake
                    mutableUi.update {
                        it.copy(phase = CapturePhase.RECORDING, message = "Recording ${newTake.cameras.size} cameras")
                    }
                } catch (error: Exception) {
                    val detail = reason(error)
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
        val manifest = JSONObject().apply {
            put("requested_at_utc", take.requestedAt.toString())
            put("finalized_at_utc", Instant.now().toString())
            put("shared_start_host_elapsed_ns", take.startedHostNs ?: JSONObject.NULL)
            put("shared_stop_host_elapsed_ns", stopHostNs ?: JSONObject.NULL)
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

    private fun cameras(): List<UsbDevice> =
        DeviceDiscovery.connectedDevices(context).sortedBy { it.deviceName }

    private fun updateCamera(usbName: String, detail: String) {
        mutableUi.update { state ->
            state.copy(cameras = state.cameras.map {
                if (it.id == usbName) it.copy(detail = detail) else it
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
        val requestedAt: Instant,
        val cameras: MutableList<CameraWorker> = mutableListOf(),
        var startedHostNs: Long? = null,
    )

    private companion object {
        const val START_TIMEOUT_MS = 18_000L
        const val STOP_TIMEOUT_MS = 12_000L
        val SESSION_TIME: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss_SSS'Z'").withZone(ZoneOffset.UTC)
    }
}
