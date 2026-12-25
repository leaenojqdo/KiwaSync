package com.example.core.transfer

import com.example.engine.RcloneRcClient
import java.io.File
import java.security.MessageDigest

sealed interface VerificationOutcome {
    data class Verified(
        val method: String,
        val remoteSizeBytes: Long,
        val matchedHashType: String? = null,
        val matchedHashValue: String? = null,
    ) : VerificationOutcome

    data class Failed(
        val reason: String,
        val remoteSizeBytes: Long? = null,
    ) : VerificationOutcome
}

data class LocalDigestSnapshot(
    val sizeBytes: Long,
    val lastModified: Long,
    val sha256Hex: String?,
    val md5Hex: String?,
    val sha1Hex: String?,
)

/**
 * Verifies remote integrity BEFORE any local source deletion is permitted.
 *
 * Verification hierarchy:
 * 1. Source unchanged check (current size & lastModified match snapshot).
 * 2. Remote object exists and byte size matches exactly.
 * 3. Hash verification (preferred: SHA-256 -> SHA-1 -> MD5) when the backend returns hashes.
 * 4. Optional full download-and-compare fallback when backend has no hashes and staging space permits.
 * If ANY step fails or cannot be completed, returns [VerificationOutcome.Failed] so the original is retained.
 */
class VerificationEngine(
    private val rcClient: RcloneRcClient,
) {
    suspend fun verifyRemoteObject(
        remoteFs: String,
        remotePath: String,
        originalSnapshot: LocalDigestSnapshot,
        currentSourceSize: Long?,
        currentSourceLastModified: Long?,
        fallbackTempDir: File?,
        availableTempBytes: Long,
    ): VerificationOutcome {
        // 1. Source must not have been modified during transfer
        if (currentSourceSize != null && currentSourceSize >= 0L && currentSourceSize != originalSnapshot.sizeBytes) {
            return VerificationOutcome.Failed(
                "El archivo local cambió de tamaño durante la transferencia ($currentSourceSize != ${originalSnapshot.sizeBytes}). Se conserva el original.",
            )
        }
        if (currentSourceLastModified != null &&
            originalSnapshot.lastModified > 0L &&
            currentSourceLastModified > 0L &&
            currentSourceLastModified != originalSnapshot.lastModified
        ) {
            return VerificationOutcome.Failed(
                "El archivo local fue modificado durante la transferencia. Se conserva el original.",
            )
        }

        // 2. Remote stat check
        val statRes = rcClient.stat(remoteFs, remotePath, showHash = true)
        val remoteEntry = statRes.getOrElse { error ->
            return VerificationOutcome.Failed("No se pudo verificar el objeto remoto: ${error.message}")
        } ?: return VerificationOutcome.Failed("El objeto remoto no existe en '$remoteFs$remotePath'.")

        if (remoteEntry.size != originalSnapshot.sizeBytes) {
            return VerificationOutcome.Failed(
                "Tamaño distinto en destino (local=${originalSnapshot.sizeBytes} B, remoto=${remoteEntry.size} B).",
                remoteSizeBytes = remoteEntry.size,
            )
        }

        // 3. Preferred hash comparison
        val matchedPair = findMatchingHash(remoteEntry.hashes, originalSnapshot)
        if (matchedPair != null) {
            val (alg, expected, actual) = matchedPair
            return if (expected.equals(actual, ignoreCase = true)) {
                VerificationOutcome.Verified(
                    method = "SIZE+HASH_${alg.uppercase()}",
                    remoteSizeBytes = remoteEntry.size,
                    matchedHashType = alg,
                    matchedHashValue = actual,
                )
            } else {
                VerificationOutcome.Failed(
                    "Discrepancia de hash $alg (local=${expected.take(12)}…, remoto=${actual.take(12)}…).",
                    remoteSizeBytes = remoteEntry.size,
                )
            }
        }

        // 4. Fallback: streaming download-and-compare when backend does not expose hashes
        if (fallbackTempDir != null && originalSnapshot.sha256Hex != null) {
            val safetyHeadroom = maxOf(100L * 1024L * 1024L, originalSnapshot.sizeBytes / 10L)
            if (availableTempBytes < originalSnapshot.sizeBytes + safetyHeadroom) {
                return VerificationOutcome.Failed(
                    "El backend no proporciona hashes y no hay espacio temporal suficiente para verificación por lectura remota. Se conserva el original.",
                    remoteSizeBytes = remoteEntry.size,
                )
            }
            val verifyFile = File(fallbackTempDir, "verify_${System.nanoTime()}.tmp")
            return try {
                val dl = rcClient.copyFile(
                    srcFs = RcloneRcClient.normalizeFs(remoteFs),
                    srcRemote = remotePath,
                    dstFs = fallbackTempDir.absolutePath,
                    dstRemote = verifyFile.name,
                    async = false,
                )
                if (dl.isFailure || !verifyFile.exists()) {
                    VerificationOutcome.Failed(
                        "Fallo en la lectura remota de verificación: ${dl.exceptionOrNull()?.message ?: "archivo no recibido"}",
                        remoteSizeBytes = remoteEntry.size,
                    )
                } else {
                    val remoteSha256 = computeSha256Streaming(verifyFile)
                    if (remoteSha256.equals(originalSnapshot.sha256Hex, ignoreCase = true)) {
                        VerificationOutcome.Verified(
                            method = "SIZE+READBACK_SHA256",
                            remoteSizeBytes = remoteEntry.size,
                            matchedHashType = "sha256",
                            matchedHashValue = remoteSha256,
                        )
                    } else {
                        VerificationOutcome.Failed(
                            "La lectura remota de verificación no coincide con el SHA-256 original.",
                            remoteSizeBytes = remoteEntry.size,
                        )
                    }
                }
            } finally {
                verifyFile.delete()
            }
        }

        return VerificationOutcome.Failed(
            "No fue posible verificar integridad (sin hash remoto ni fallback disponible). Se conserva el original.",
            remoteSizeBytes = remoteEntry.size,
        )
    }

    private fun findMatchingHash(
        remoteHashes: Map<String, String>,
        local: LocalDigestSnapshot,
    ): Triple<String, String, String>? {
        val normalized = remoteHashes.entries.associate { it.key.lowercase() to it.value }
        normalized["sha256"]?.takeIf { it.isNotBlank() }?.let { remote ->
            local.sha256Hex?.let { return Triple("sha256", it, remote) }
        }
        normalized["sha1"]?.takeIf { it.isNotBlank() }?.let { remote ->
            local.sha1Hex?.let { return Triple("sha1", it, remote) }
        }
        normalized["md5"]?.takeIf { it.isNotBlank() }?.let { remote ->
            local.md5Hex?.let { return Triple("md5", it, remote) }
        }
        return null
    }

    private fun computeSha256Streaming(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = stream.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
