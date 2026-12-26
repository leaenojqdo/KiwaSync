package com.example.core.serve

import com.example.core.security.EncryptedEnvelope
import com.example.core.security.VaultCipher
import java.nio.ByteBuffer
import java.nio.CharBuffer

/**
 * Seals and unseals per-server HTTP/WebDAV passwords using [VaultCipher] (AndroidKeyStore AES-256-GCM).
 * Plaintext passwords are never written to Room, SharedPreferences, DataStore, or logs.
 */
class ServerCredentialStore(
    private val cipher: VaultCipher,
) {
    fun seal(passwordChars: CharArray): ByteArray {
        val byteBuf = Charsets.UTF_8.encode(CharBuffer.wrap(passwordChars))
        val plainBytes = ByteArray(byteBuf.remaining())
        byteBuf.get(plainBytes)
        return try {
            cipher.encrypt(plainBytes).toByteArray()
        } finally {
            plainBytes.fill(0)
            if (byteBuf.hasArray()) byteBuf.array().fill(0)
        }
    }

    fun unseal(blob: ByteArray): Result<CharArray> = runCatching {
        val envelope = EncryptedEnvelope.fromByteArray(blob)
        val plainBytes = cipher.decrypt(envelope)
        try {
            val charBuf = Charsets.UTF_8.decode(ByteBuffer.wrap(plainBytes))
            CharArray(charBuf.remaining()).also { charBuf.get(it) }
        } finally {
            plainBytes.fill(0)
        }
    }
}
