package ai.datra.trinetcapture

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

internal const val START_TRIM_DIRECTORY = ".start-trim"

internal class StartTrimRecoveryException(cause: Exception, recoveryError: Exception) :
    IllegalStateException("Could not restore the original camera folders.", cause) {
    init {
        addSuppressed(recoveryError)
    }
}

internal class StartTrimFiles(private val take: File) {
    private val stage = File(take, START_TRIM_DIRECTORY)
    val replacements = File(stage, "replacements")
    private val originals = File(stage, "originals")

    fun prepare() {
        check(!stage.exists() && replacements.mkdirs() && originals.mkdir()) {
            "Could not prepare files for start trimming."
        }
    }

    fun publish() {
        for (replacement in checkNotNull(replacements.listFiles())) {
            val camera = File(take, replacement.name)
            move(camera, File(originals, replacement.name))
            move(replacement, camera)
        }
    }

    fun rollback() {
        for (original in originals.listFiles().orEmpty()) {
            val camera = File(take, original.name)
            check(camera.deleteRecursively()) { "Could not remove the staged replacement for ${camera.name}." }
            move(original, camera)
        }
        discard()
    }

    fun discard() {
        check(stage.deleteRecursively()) { "Could not remove temporary start-trim files." }
    }

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE)
    }
}
