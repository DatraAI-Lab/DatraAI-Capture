package ai.datra.trinetcapture

internal const val TARGET_START_SKEW_NS = 16_000_000L

internal data class StartFrameMatch(val timestamps: List<Long>, val baseCamera: Int) {
    val skewNs: Long = timestamps.max() - timestamps.min()
}

/** Find the tightest window that includes a decodable start from each camera. */
internal fun matchStartFrames(
    candidates: List<List<Long>>,
    baseCamera: Int,
): StartFrameMatch? {
    if (candidates.any { it.isEmpty() }) return null
    val starts = candidates.flatten().distinct().sorted()
    return starts.mapNotNull { lowerBound ->
        // For a given earliest timestamp the first eligible frame from each
        // camera gives the smallest possible end of that window.
        val timestamps = candidates.map { frames ->
            frames.filter { it >= lowerBound }.minOrNull() ?: return@mapNotNull null
        }
        StartFrameMatch(timestamps, baseCamera)
    }.minByOrNull { it.skewNs }
}
