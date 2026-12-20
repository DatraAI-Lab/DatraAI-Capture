package ai.datra.trinetcapture

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var model: CaptureViewModel
    private var exportTake: File? = null

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) model.start() else model.permissionDenied()
    }

    private val createExport = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val take = exportTake
        exportTake = null
        if (uri != null && take != null) model.export(take, uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model = ViewModelProvider(this)[CaptureViewModel::class.java]
        exportTake = savedInstanceState?.getString("export_take")?.let(::File)
        setContent {
            val ui by model.ui.collectAsState()
            LaunchedEffect(ui.phase) {
                if (ui.phase == CapturePhase.IDLE) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFFB4F388),
                    onPrimary = Color(0xFF192D0B),
                    background = Color(0xFF10140F),
                    surface = Color(0xFF191F18),
                ),
            ) {
                CaptureScreen(ui, ::startCapture, model::stop) { take ->
                    exportTake = take
                    createExport.launch("${take.name}.zip")
                }
                ui.preview?.let { preview ->
                    CameraPreviewDialog(
                        preview, model::selectPreview, model::setPreviewRole, model::confirmPreview, model::cancelPreview,
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("export_take", exportTake?.absolutePath)
        super.onSaveInstanceState(outState)
    }

    private fun startCapture() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            model.start()
        } else {
            requestCamera.launch(Manifest.permission.CAMERA)
        }
    }
}

@Composable
private fun CaptureScreen(
    ui: CaptureUi,
    startCapture: () -> Unit,
    stopCapture: () -> Unit,
    export: (File) -> Unit,
) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Datra Capture", style = MaterialTheme.typography.headlineMedium)
            Text(
                "${ui.connected} of 3 USB cameras connected",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleMedium,
            )
            if (ui.connected == 0) {
                Text("Connect the Trinets in USB webcam mode through your phone’s hub.")
            }
            ui.cameras.forEach { camera ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text(camera.label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Column(Modifier.weight(2f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(camera.detail, style = MaterialTheme.typography.bodyMedium)
                            camera.warnings.forEach { warning ->
                                Text(
                                    warning,
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                }
            }
            when (ui.phase) {
                CapturePhase.IDLE -> Button(
                    onClick = startCapture,
                    enabled = ui.connected > 0 && !ui.exporting,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (ui.connected == 1) "Record 1 camera" else "Record ${ui.connected} cameras")
                }
                CapturePhase.RECORDING -> Button(
                    onClick = stopCapture,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Stop and save") }
                CapturePhase.STARTING, CapturePhase.SAVING ->
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                CapturePhase.ASSIGNING -> Unit
            }
            ui.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (ui.takes.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("Saved takes", style = MaterialTheme.typography.titleMedium)
            }
            ui.takes.forEach { take ->
                Text(take.name, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(
                    onClick = { export(take) },
                    enabled = ui.phase == CapturePhase.IDLE && !ui.exporting,
                ) { Text(if (ui.exporting) "Exporting…" else "Export take as ZIP") }
            }
        }
    }
}
