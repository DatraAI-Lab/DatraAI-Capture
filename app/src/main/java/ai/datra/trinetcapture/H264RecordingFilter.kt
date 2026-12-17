package ai.datra.trinetcapture

import com.panoculon.trinet.sdk.sei.NalParser
import com.panoculon.trinet.sdk.sei.NalSlice
import java.io.ByteArrayOutputStream

internal class H264RecordingFilter {
    private var sps: NalSlice? = null
    private var pps: NalSlice? = null
    private var needsKeyframe = true
    var incompleteUnits = 0L
        private set
    var skippedFrames = 0L
        private set

    var isKeyframe = false
        private set

    fun forRecording(annexB: ByteArray, includeKeyframeConfiguration: Boolean = false): ByteArray? {
        val nals = NalParser.splitNalUnits(annexB)
        val currentSps = nals.lastOrNull { it.h264Type == 7 }
        val currentPps = nals.lastOrNull { it.h264Type == 8 }
        val slices = nals.filter { it.h264Type in 1..5 }
        if (nals.isEmpty() || slices.any { it.length <= 1 } ||
            (slices.isEmpty() && nals.any { it.h264Type == 6 })
        ) {
            // Trinet delivers one access unit per frame, including the picture after the sensor SEI.
            // A missing picture can break the reference chain until the next IDR.
            rejectUnit()
            return null
        }

        if (currentSps != null) sps = currentSps
        if (currentPps != null) pps = currentPps
        if (slices.isEmpty()) {
            if (currentSps != null || currentPps != null) needsKeyframe = true
            return null
        }
        isKeyframe = slices.any { it.h264Type == 5 }
        if (!needsKeyframe && !(isKeyframe && includeKeyframeConfiguration)) return annexB

        val savedSps = sps
        val savedPps = pps
        if (savedSps == null || savedPps == null || !isKeyframe) {
            skippedFrames++
            return null
        }
        needsKeyframe = false
        if (currentSps != null && currentPps != null) return annexB

        // Replace any in-band configuration with the current pair, after an optional AUD.
        val output = ByteArrayOutputStream(annexB.size + savedSps.length + savedPps.length + 8)
        val aud = nals.firstOrNull()?.takeIf { it.h264Type == 9 }
        if (aud != null) output.writeNal(aud)
        output.writeNal(savedSps)
        output.writeNal(savedPps)
        for (nal in nals) {
            if (nal !== aud && nal.h264Type != 7 && nal.h264Type != 8) output.writeNal(nal)
        }
        return output.toByteArray()
    }

    fun rejectUnit() {
        incompleteUnits++
        needsKeyframe = true
    }

    private fun ByteArrayOutputStream.writeNal(nal: NalSlice) {
        write(0)
        write(0)
        write(0)
        write(1)
        write(nal.source, nal.offset, nal.length)
    }
}
