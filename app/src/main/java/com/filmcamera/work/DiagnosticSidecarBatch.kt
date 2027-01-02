package com.filmcamera.work

import java.io.File

internal data class DiagnosticSidecar(
    val source: File,
    val displayName: String,
)

internal data class DiagnosticSidecarTarget(
    val label: String,
    val collection: String,
    val relativePath: String?,
    val relatedToJpeg: Boolean,
)

internal fun diagnosticSidecarTargets(apiLevel: Int): List<DiagnosticSidecarTarget> = buildList {
    if (apiLevel >= 29) {
        add(
            DiagnosticSidecarTarget(
                label = "files-dcim",
                collection = "files",
                relativePath = "DCIM/FilmCamera",
                relatedToJpeg = apiLevel >= 30,
            ),
        )
        add(
            DiagnosticSidecarTarget(
                label = "downloads",
                collection = "downloads",
                relativePath = "Download/FilmCamera",
                relatedToJpeg = false,
            ),
        )
    }
    add(
        DiagnosticSidecarTarget(
            label = "direct-dcim",
            collection = "direct",
            relativePath = null,
            relatedToJpeg = false,
        ),
    )
}

internal object DiagnosticSidecarBatch {
    fun <T> publish(
        sidecars: List<DiagnosticSidecar>,
        targets: List<DiagnosticSidecarTarget>,
        publishOne: (DiagnosticSidecarTarget, DiagnosticSidecar) -> T,
        rollback: (T) -> Unit,
        onFailure: (DiagnosticSidecarTarget, DiagnosticSidecar, Exception) -> Unit,
    ): List<T> {
        require(sidecars.isNotEmpty()) { "No diagnostic sidecars to export" }
        require(targets.isNotEmpty()) { "No diagnostic export locations available" }

        val failures = mutableListOf<String>()
        for (target in targets) {
            val published = mutableListOf<T>()
            try {
                sidecars.forEach { sidecar -> published += publishOne(target, sidecar) }
                return published
            } catch (e: Exception) {
                published.forEachIndexed { index, receipt ->
                    try {
                        rollback(receipt)
                    } catch (rollbackError: Exception) {
                        val sidecar = sidecars[index]
                        onFailure(target, sidecar, rollbackError)
                        failures += "${target.label}:rollback:${sidecar.displayName}:${exceptionSummary(rollbackError)}"
                    }
                }
                val failedSidecar = sidecars[published.size.coerceAtMost(sidecars.lastIndex)]
                onFailure(target, failedSidecar, e)
                failures += "${target.label}:${failedSidecar.displayName}:${exceptionSummary(e)}"
            }
        }
        error("Diagnostic sidecar export failed all locations: ${failures.joinToString(" | ")}")
    }

    private fun exceptionSummary(error: Exception): String {
        val chain = generateSequence(error as Throwable?) { it.cause }
            .map { "${it.javaClass.simpleName}:${it.message ?: "(no message)"}" }
            .toList()
        return chain.joinToString(" caused by ")
    }
}
