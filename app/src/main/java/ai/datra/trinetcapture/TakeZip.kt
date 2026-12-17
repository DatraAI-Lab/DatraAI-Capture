package ai.datra.trinetcapture

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun writeTakeZip(take: File, zip: ZipOutputStream) {
    val manifest = JSONObject(File(take, "session.json").readText())
    val cameras = manifest.optJSONArray("cameras") ?: JSONArray()
    val legacyCameras = mutableSetOf<String>()
    for (index in 0 until cameras.length()) {
        val camera = cameras.getJSONObject(index)
        val folder = camera.optString("recording_folder")
        if (!folder.startsWith("aligned/")) continue
        legacyCameras += camera.getString("camera")
        camera.put("recording_folder", folder.removePrefix("aligned/"))
        val timestamps = camera.optString("host_frame_times")
        if (timestamps.startsWith("aligned/")) {
            camera.put("host_frame_times", timestamps.removePrefix("aligned/"))
        }
    }

    zip.setLevel(Deflater.NO_COMPRESSION)
    for (file in take.walkTopDown().onEnter { it.name != START_TRIM_DIRECTORY }
        .filter { it.isFile && it.name != ALIGNMENT_CALIBRATION_FILE }
    ) {
        val relativePath = file.relativeTo(take).invariantSeparatorsPath
        val exportPath = relativePath.removePrefix("aligned/")
        val camera = exportPath.substringBefore('/')
        if (relativePath.startsWith("aligned/")) {
            if (camera !in legacyCameras) continue
        } else if (camera in legacyCameras) {
            continue
        }
        zip.putNextEntry(ZipEntry("${take.name}/$exportPath"))
        if (relativePath == "session.json" && legacyCameras.isNotEmpty()) {
            zip.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
        } else {
            file.inputStream().buffered().use { it.copyTo(zip) }
        }
        zip.closeEntry()
    }
}
