package com.filmcamera.work

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticSidecarBatchTest {
    private val sidecars = listOf(
        DiagnosticSidecar(File("debug.json"), "debug.json"),
        DiagnosticSidecar(File("manifest.json"), "manifest.json"),
    )

    @Test
    fun api30PrefersDcimFilesRelatedToPublishedJpeg() {
        val targets = diagnosticSidecarTargets(30)

        assertEquals("files-dcim", targets.first().label)
        assertEquals("DCIM/FilmCamera", targets.first().relativePath)
        assertTrue(targets.first().relatedToJpeg)
        assertEquals("downloads", targets[1].label)
        assertEquals("direct-dcim", targets.last().label)
    }

    @Test
    fun failedFirstLocationRollsBackPartialBundleBeforeFallback() {
        val targets = diagnosticSidecarTargets(30).take(2)
        val publishedAt = mutableListOf<String>()
        val rolledBack = mutableListOf<String>()
        val result = DiagnosticSidecarBatch.publish(
            sidecars = sidecars,
            targets = targets,
            publishOne = { target, sidecar ->
                if (target.label == "files-dcim" && sidecar.displayName == "manifest.json") {
                    throw IllegalArgumentException("provider rejected relative path")
                }
                "${target.label}:${sidecar.displayName}".also(publishedAt::add)
            },
            rollback = rolledBack::add,
            onFailure = { _, _, _ -> },
        )

        assertEquals(listOf("files-dcim:debug.json", "downloads:debug.json", "downloads:manifest.json"), publishedAt)
        assertEquals(listOf("files-dcim:debug.json"), rolledBack)
        assertEquals(listOf("downloads:debug.json", "downloads:manifest.json"), result)
    }

    @Test
    fun totalFailureIncludesCollectionAttemptAndProviderCause() {
        val targets = diagnosticSidecarTargets(29).take(2)
        val error = runCatching {
            DiagnosticSidecarBatch.publish(
                sidecars = sidecars,
                targets = targets,
                publishOne = { target, _ -> throw IllegalStateException("${target.collection} denied") },
                rollback = {},
                onFailure = { _, _, _ -> },
            )
        }.exceptionOrNull()

        assertTrue(error?.message.orEmpty().contains("files-dcim:debug.json"))
        assertTrue(error?.message.orEmpty().contains("IllegalStateException:files denied"))
        assertTrue(error?.message.orEmpty().contains("downloads:debug.json"))
    }
}
