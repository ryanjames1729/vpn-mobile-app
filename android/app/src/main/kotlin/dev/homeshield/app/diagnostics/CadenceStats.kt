package dev.homeshield.app.diagnostics

/** How regularly a periodic background job actually ran. All intervals are in minutes. */
data class CadenceStats(
    val runs: Int,
    val firstEpochSeconds: Long?,
    val lastEpochSeconds: Long?,
    val minIntervalMinutes: Long?,
    val medianIntervalMinutes: Long?,
    val maxIntervalMinutes: Long?,
) {
    companion object {
        fun from(timestampsEpochSeconds: List<Long>): CadenceStats {
            val sorted = timestampsEpochSeconds.sorted()
            val intervals = sorted.zipWithNext { a, b -> (b - a) / 60 }.sorted()
            return CadenceStats(
                runs = sorted.size,
                firstEpochSeconds = sorted.firstOrNull(),
                lastEpochSeconds = sorted.lastOrNull(),
                minIntervalMinutes = intervals.firstOrNull(),
                medianIntervalMinutes = intervals.getOrNull(intervals.size / 2),
                maxIntervalMinutes = intervals.lastOrNull(),
            )
        }
    }
}
