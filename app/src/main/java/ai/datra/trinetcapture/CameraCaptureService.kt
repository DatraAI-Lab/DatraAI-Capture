package ai.datra.trinetcapture

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

// Trinet SDK 0.5.3 stores its USB frame callback in a static field. The three
// manifest entries give each SDK instance and its recorder a private process.
class FirstCameraService : CameraCaptureService()
class SecondCameraService : CameraCaptureService()
class ThirdCameraService : CameraCaptureService()

abstract class CameraCaptureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var startJob: Job? = null
    private var finishJob: Job? = null
    @Volatile private var capture: CameraRecording? = null
    private var destroyed = false

    private val commands = Messenger(Handler(Looper.getMainLooper()) { message ->
        when (message.what) {
            START -> {
                val client = message.replyTo
                if (startJob == null && finishJob == null) {
                    val data = message.data
                    startJob = scope.launch {
                        try {
                            val recording = CameraRecording(
                                context = applicationContext,
                                usbName = checkNotNull(data.getString(USB_NAME)),
                                folder = File(checkNotNull(data.getString(FOLDER))),
                                probeEnabled = data.getBoolean(PROBE),
                                onStatus = { detail -> client.sendText(STATUS, detail) },
                                onWarning = { detail -> client.sendText(WARNING, detail) },
                                onFailure = { detail -> client.sendText(FAILED, detail) },
                                onReady = { client.sendTime(READY, it) },
                                onCandidate = { client.sendTime(CANDIDATE, it) },
                                onRecording = { client.sendTime(RECORDING, it) },
                            )
                            capture = recording

                            recording.start()
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            val detail = error.message ?: error.javaClass.simpleName
                            capture?.noteProblem(detail) ?: client.sendText(FAILED, detail)
                        }
                    }
                }
                true
            }
            ARM -> {
                capture?.arm(message.data.getLong(TIME))
                true
            }
            COMMIT -> {
                capture?.commit(message.data.getLong(TIME))
                true
            }
            STOP -> {
                finish(message.replyTo)
                true
            }
            else -> false
        }
    })

    override fun onBind(intent: Intent): IBinder = commands.binder

    private fun finish(client: Messenger? = null) {
        if (finishJob != null) return
        val starting = startJob
        finishJob = scope.launch {
            val report = try {
                starting?.cancelAndJoin()
                capture?.finish()
            } catch (error: Exception) {
                JSONObject().put("error", error.message ?: error.javaClass.simpleName)
            }
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                capture = null
                startJob = null
                finishJob = null
                client?.sendText(FINISHED, report?.toString())
                if (destroyed) scope.cancel()
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        if (startJob == null && finishJob == null) scope.cancel() else finish()
        super.onDestroy()
    }
}

internal class CameraWorker(
    private val context: Context,
    index: Int,
    val usbName: String,
    val folder: File,
    val label: String,
    private val onStatus: (String) -> Unit,
    private val onWarning: (String) -> Unit,
    private val onCandidate: (Long) -> Unit,
    private val onFailure: (Throwable) -> Unit,
) {
    private val serviceClass = SERVICES[index]
    private val connected = CompletableDeferred<Messenger>()
    private val ready = CompletableDeferred<Long>()
    private val recording = CompletableDeferred<Long>()
    private val finished = CompletableDeferred<String?>()
    @Volatile var problem: String? = null
        private set
    private var bound = false

    private val replies = Messenger(Handler(Looper.getMainLooper()) { message ->
        val text = message.data.getString(TEXT)
        when (message.what) {
            STATUS -> if (problem == null && text != null) onStatus(text)
            WARNING -> if (text != null) onWarning(text)
            READY -> ready.complete(message.data.getLong(TIME))
            CANDIDATE -> onCandidate(message.data.getLong(TIME))
            RECORDING -> recording.complete(message.data.getLong(TIME))
            FAILED -> fail(text ?: "The capture process failed.")
            FINISHED -> finished.complete(text)
        }
        true
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            connected.complete(Messenger(binder))
        }

        override fun onServiceDisconnected(name: ComponentName) = lost()
        override fun onBindingDied(name: ComponentName) = lost()
        override fun onNullBinding(name: ComponentName) = lost()

        private fun lost() {
            val error = IllegalStateException("$label capture process disconnected.")
            fail(checkNotNull(error.message))
            connected.completeExceptionally(error)
            finished.completeExceptionally(error)
        }
    }

    suspend fun start(probe: Boolean): Long {
        bound = context.bindService(Intent(context, serviceClass), connection, Context.BIND_AUTO_CREATE)
        check(bound) { "Could not bind the capture process for $label." }
        val payload = Bundle().apply {
            putString(USB_NAME, usbName)
            putString(FOLDER, folder.absolutePath)
            putBoolean(PROBE, probe)
        }
        send(connected.await(), START, payload)
        return ready.await()
    }

    suspend fun arm(deadlineNs: Long) {
        send(connected.await(), ARM, timePayload(deadlineNs))
    }

    suspend fun commit(firstFrameNs: Long): Long {
        send(connected.await(), COMMIT, timePayload(firstFrameNs))
        return recording.await()
    }

    @Synchronized
    fun fail(detail: String) {
        if (problem == null) {
            problem = detail
            onWarning(detail)
            onFailure(IllegalStateException("$label — $detail"))
        }
        val error = IllegalStateException("$label — $detail")
        ready.completeExceptionally(error)
        recording.completeExceptionally(error)
    }

    suspend fun stop(): JSONObject? {
        if (!bound) return null
        send(connected.await(), STOP)
        return finished.await()?.let(::JSONObject)
    }

    fun close() {
        if (bound) {
            bound = false
            context.unbindService(connection)
        }
    }

    private fun send(service: Messenger, command: Int, payload: Bundle? = null) {
        service.send(Message.obtain(null, command).apply {
            replyTo = replies
            if (payload != null) data = payload
        })
    }

    companion object {
        private val SERVICES = listOf(FirstCameraService::class.java, SecondCameraService::class.java, ThirdCameraService::class.java)
        val CAMERA_COUNT = SERVICES.size
    }
}

private fun Messenger.sendText(code: Int, value: String? = null) {
    try {
        send(Message.obtain(null, code).apply { data = Bundle().apply { putString(TEXT, value) } })
    } catch (_: RemoteException) {
        // The activity process can disappear while a worker is closing.
    }
}

private fun timePayload(timestamp: Long) = Bundle().apply { putLong(TIME, timestamp) }

private fun Messenger.sendTime(code: Int, timestamp: Long) {
    try {
        send(Message.obtain(null, code).apply { data = timePayload(timestamp) })
    } catch (_: RemoteException) {
        // The activity process can disappear while a worker is closing.
    }
}

private const val START = 1
private const val STOP = 2
private const val STATUS = 3
private const val READY = 4
private const val FAILED = 5
private const val FINISHED = 6
private const val TEXT = "text"
private const val USB_NAME = "usb_name"
private const val FOLDER = "folder"
private const val PROBE = "probe"
private const val ARM = 7
private const val CANDIDATE = 8
private const val COMMIT = 9
private const val RECORDING = 10
private const val WARNING = 11
private const val TIME = "time_ns"
