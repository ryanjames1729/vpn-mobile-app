package dev.homeshield.app.audit

/**
 * Decides which installed apps are new since the last look.
 *
 * The first look is a baseline: with nothing to compare against, nothing is
 * new. An app that is updated keeps its package name and is not new. One
 * that is removed and installed again is.
 */
object NewApps {
    sealed interface Outcome {
        /** [added] is new since the stored list; [store] is the list to keep from now on. */
        data class Compared(val added: Set<String>, val store: Set<String>) : Outcome

        /**
         * The current list is too short to be the real one, so it was neither
         * compared nor stored. Otherwise one bad read would make every app
         * look new on the next good one.
         */
        data object Implausible : Outcome
    }

    fun compare(previous: Set<String>?, current: Set<String>): Outcome {
        if (previous == null) return Outcome.Compared(emptySet(), current)
        if (current.size * 2 < previous.size) return Outcome.Implausible
        return Outcome.Compared(current - previous, current)
    }

    /** What the notification says. Pure, so the wording is tested. */
    data class Notice(val title: String, val lines: List<String>)

    const val MAX_LISTED = 5

    fun notice(added: Set<String>, snapshot: AuditSnapshot): Notice? {
        if (added.isEmpty()) return null
        val access = snapshot.accessByPackage
        // Sideloaded first, then apps holding access, then the rest by name.
        val apps = added.map { snapshot.apps[it] ?: unknownApp(it) }
            .sortedWith(
                compareBy(
                    { !it.source.isSideloaded() },
                    { access[it.packageName].isNullOrEmpty() },
                    { it.label.lowercase() },
                ),
            )
        fun line(app: AuditedApp): String {
            val held = access[app.packageName].orEmpty().joinToString(", ") { it.title.lowercase() }
            val tail = if (held.isEmpty()) "" else " Has: $held."
            return "${app.label} (${app.packageName}). ${describeSource(app)}.$tail"
        }
        if (apps.size == 1) {
            return Notice("New app installed: ${apps[0].label}", listOf(line(apps[0])))
        }
        val listed = apps.take(MAX_LISTED).map(::line)
        val more = apps.size - listed.size
        return Notice(
            "${apps.size} new apps installed",
            if (more > 0) listed + "and $more more. Open homeshield to see them all." else listed,
        )
    }

    private fun unknownApp(packageName: String) = AuditedApp(
        packageName = packageName,
        label = packageName,
        source = InstallSource.UNKNOWN,
        installer = null,
        installerLabel = null,
        firstInstalledMillis = 0,
    )
}
