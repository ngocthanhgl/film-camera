package com.filmcamera.engine

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal object SpektraCoreCache {
    fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun matches(file: File, expectedHash: String): Boolean {
        if (!file.isFile) return false
        return try {
            file.inputStream().use { sha256(it) == expectedHash.lowercase() }
        } catch (_: IOException) {
            false
        }
    }

    fun copyVerified(source: InputStream, destination: File, expectedHash: String) {
        source.use { input ->
            val parent = destination.parentFile
                ?: throw IOException("Spektra core destination has no parent directory")
            if (!parent.isDirectory && !parent.mkdirs()) {
                throw IOException("cannot create Spektra core cache directory: $parent")
            }

            val temporary = File(parent, "${destination.name}.new")
            try {
                temporary.outputStream().use { output -> input.copyTo(output) }
                val actualHash = temporary.inputStream().use(::sha256)
                if (actualHash != expectedHash.lowercase()) {
                    throw IOException("Spektra core SHA-256 mismatch: expected $expectedHash, got $actualHash")
                }
                try {
                    Files.move(
                        temporary.toPath(),
                        destination.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        temporary.toPath(),
                        destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            } finally {
                temporary.delete()
            }
        }
    }
}
