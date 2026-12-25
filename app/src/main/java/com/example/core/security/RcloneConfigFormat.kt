package com.example.core.security

import com.example.engine.EngineStatus
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Matches the official format detection rules in `github.com/rclone/rclone/fs/config/crypt.go`.
 */
sealed interface RcloneConfigKind {
    data object Empty : RcloneConfigKind
    data object Plaintext : RcloneConfigKind
    data object EncryptedV0 : RcloneConfigKind
    data class UnsupportedEncrypted(val header: String) : RcloneConfigKind
}

data class ParsedRemoteHeader(
    val name: String,
    val type: String,
)

sealed interface RcloneConfigValidation {
    data class Valid(
        val remotes: List<ParsedRemoteHeader>,
    ) : RcloneConfigValidation

    data class Invalid(
        val reason: String,
    ) : RcloneConfigValidation
}

/**
 * Interface for official `RCLONE_ENCRYPT_V0:` encryption/decryption (NaCl secretbox / XSalsa20-Poly1305).
 * Production uses [LibrcloneConfigCrypto], which calls the real Go implementation inside `librclone.aar`.
 * Never simulates cryptography when the native library is missing.
 */
interface RcloneConfigCrypto {
    fun isAvailable(): Boolean
    fun decryptConfigV0(rawBytes: ByteArray, password: CharArray): Result<ByteArray>
    fun encryptConfigV0(plaintextBytes: ByteArray, password: CharArray): Result<ByteArray>
    fun validateWithEngine(plaintextBytes: ByteArray): Result<Unit>
}

class LibrcloneConfigCrypto : RcloneConfigCrypto {

    private val bridgeClass: Class<*>? by lazy {
        runCatching { Class.forName(EngineStatus.GOMOBILE_CLASS_NAME) }.getOrNull()
    }

    private val decryptMethod by lazy {
        runCatching {
            bridgeClass?.getMethod("rcloneDecryptConfigBytes", ByteArray::class.java, String::class.java)
        }.getOrNull()
    }

    private val encryptMethod by lazy {
        runCatching {
            bridgeClass?.getMethod("rcloneEncryptConfigBytes", ByteArray::class.java, String::class.java)
        }.getOrNull()
    }

    private val validateMethod by lazy {
        runCatching {
            bridgeClass?.getMethod("rcloneValidateConfigBytes", ByteArray::class.java)
        }.getOrNull()
    }

    override fun isAvailable(): Boolean = decryptMethod != null && encryptMethod != null

    override fun decryptConfigV0(rawBytes: ByteArray, password: CharArray): Result<ByteArray> {
        val method = decryptMethod
            ?: return Result.failure(
                IllegalStateException("librclone.aar actualizado requerido para descifrar archivos RCLONE_ENCRYPT_V0."),
            )
        return runCatching {
            val out = method.invoke(null, rawBytes, String(password)) as? ByteArray
                ?: error("Respuesta vacía del motor al descifrar rclone.conf")
            out
        }.recoverCatching { err ->
            val cause = err.cause ?: err
            throw IllegalArgumentException(
                LogSanitizer.sanitize(cause.message ?: "Contraseña incorrecta o archivo rclone.conf dañado."),
            )
        }
    }

    override fun encryptConfigV0(plaintextBytes: ByteArray, password: CharArray): Result<ByteArray> {
        val method = encryptMethod
            ?: return Result.failure(
                IllegalStateException("librclone.aar actualizado requerido para cifrar archivos RCLONE_ENCRYPT_V0."),
            )
        return runCatching {
            val out = method.invoke(null, plaintextBytes, String(password)) as? ByteArray
                ?: error("Respuesta vacía del motor al cifrar rclone.conf")
            out
        }.recoverCatching { err ->
            val cause = err.cause ?: err
            throw IllegalArgumentException(
                LogSanitizer.sanitize(cause.message ?: "No se pudo cifrar rclone.conf con la contraseña indicada."),
            )
        }
    }

    override fun validateWithEngine(plaintextBytes: ByteArray): Result<Unit> {
        val method = validateMethod ?: return Result.success(Unit)
        return runCatching {
            method.invoke(null, plaintextBytes)
            Unit
        }.recoverCatching { err ->
            val cause = err.cause ?: err
            throw IllegalArgumentException(
                LogSanitizer.sanitize(cause.message ?: "Sintaxis INI rechazada por el parser de rclone."),
            )
        }
    }
}

/**
 * Pure Kotlin inspection and validation matching official rclone `configfile` / `crypt.go` rules.
 * Never logs or includes credential values in error messages.
 */
object RcloneConfigFormat {

    const val MAX_CONFIG_FILE_BYTES: Int = 5 * 1024 * 1024 // 5 MiB
    const val ENCRYPT_V0_HEADER = "RCLONE_ENCRYPT_V0:"

    private val referenceRegex = Regex("""%\([^)]+\)s""")
    private val validRemoteNameRegex = Regex("""^[A-Za-z0-9_.\- +@]+$""")

    /**
     * Exact header detection matching `github.com/rclone/rclone/fs/config/crypt.go`:
     * skips empty lines, `#` comments, and `;` comments, then inspects the first content line.
     */
    fun inspect(bytes: ByteArray): RcloneConfigKind {
        if (bytes.isEmpty()) return RcloneConfigKind.Empty
        if (bytes.any { it == 0.toByte() }) return RcloneConfigKind.Plaintext // rejected by validator as binary

        val text = decodeUtf8Strict(bytes) ?: return RcloneConfigKind.Plaintext
        var firstNonCommentLine: String? = null
        val lines = text.lineSequence()
        for (rawLine in lines) {
            val cleaned = rawLine.removePrefix("\uFEFF").trim()
            if (cleaned.isEmpty() || cleaned.startsWith('#') || cleaned.startsWith(';')) {
                continue
            }
            firstNonCommentLine = cleaned
            break
        }

        val first = firstNonCommentLine ?: return RcloneConfigKind.Empty
        return when {
            first == ENCRYPT_V0_HEADER -> RcloneConfigKind.EncryptedV0
            first.startsWith("RCLONE_ENCRYPT_V") -> RcloneConfigKind.UnsupportedEncrypted(first.take(40))
            else -> RcloneConfigKind.Plaintext
        }
    }

    /**
     * Validates plaintext `rclone.conf` bytes without ever exposing secret values in error messages.
     */
    fun validatePlaintext(bytes: ByteArray, requireAtLeastOneRemote: Boolean = true): RcloneConfigValidation {
        if (bytes.isEmpty()) {
            return RcloneConfigValidation.Invalid("El archivo rclone.conf está vacío.")
        }
        if (bytes.size > MAX_CONFIG_FILE_BYTES) {
            return RcloneConfigValidation.Invalid("El archivo supera el límite máximo permitido (5 MiB).")
        }
        if (bytes.any { it == 0.toByte() }) {
            return RcloneConfigValidation.Invalid("El archivo contiene datos binarios y no es un rclone.conf válido.")
        }

        // Reject KiwaSync's own backup format clearly if picked by mistake
        if (isLikelyKiwaVaultBackup(bytes)) {
            return RcloneConfigValidation.Invalid(
                "Este archivo parece un respaldo cifrado propio de KiwaSync (.enc), no un rclone.conf oficial.",
            )
        }

        val text = decodeUtf8Strict(bytes)
            ?: return RcloneConfigValidation.Invalid("Codificación no válida: rclone.conf debe ser texto UTF-8.")

        val sections = linkedMapOf<String, MutableMap<String, String>>()
        var currentSection: String? = null

        text.lineSequence().forEachIndexed { idx, rawLine ->
            val lineNum = idx + 1
            val line = (if (idx == 0) rawLine.removePrefix("\uFEFF") else rawLine).trimEnd('\r')
            val trimmed = line.trim()

            if (trimmed.isEmpty() || trimmed.startsWith('#') || trimmed.startsWith(';')) {
                return@forEachIndexed
            }

            if (trimmed.startsWith('[')) {
                if (!trimmed.endsWith(']')) {
                    return RcloneConfigValidation.Invalid("Sección malformada en la línea $lineNum (falta ']').")
                }
                val sectionName = trimmed.substring(1, trimmed.length - 1).trim()
                if (sectionName.isEmpty()) {
                    return RcloneConfigValidation.Invalid("Nombre de remoto vacío en la línea $lineNum.")
                }
                if (sectionName.startsWith(':')) {
                    return RcloneConfigValidation.Invalid("La sección en la línea $lineNum usa el prefijo reservado ':'.")
                }
                if (!validRemoteNameRegex.matches(sectionName)) {
                    return RcloneConfigValidation.Invalid("El nombre de remoto en la línea $lineNum contiene caracteres no permitidos.")
                }
                if (sections.containsKey(sectionName)) {
                    return RcloneConfigValidation.Invalid("Sección de remoto duplicada: '$sectionName' (línea $lineNum).")
                }
                sections[sectionName] = linkedMapOf()
                currentSection = sectionName
                return@forEachIndexed
            }

            val section = currentSection
                ?: return RcloneConfigValidation.Invalid(
                    "Línea $lineNum fuera de una sección [remoto]: formato incompatible con rclone.conf.",
                )

            val eqIdx = line.indexOf('=')
            if (eqIdx <= 0) {
                return RcloneConfigValidation.Invalid("Parámetro inválido en la línea $lineNum (se esperaba 'clave = valor').")
            }

            val key = line.substring(0, eqIdx).trim()
            val value = line.substring(eqIdx + 1).trim()
            if (key.isEmpty()) {
                return RcloneConfigValidation.Invalid("Clave vacía en la línea $lineNum.")
            }
            // Match official rclone CheckValue() restriction against goconfig %(key)s expansion
            if (referenceRegex.containsMatchIn(value)) {
                return RcloneConfigValidation.Invalid(
                    "El valor de '$key' en la línea $lineNum contiene una referencia %(key)s no permitida por rclone.",
                )
            }
            val trimmedValue = value
            if (trimmedValue.length >= 6 && trimmedValue.startsWith("\"\"\"") && !trimmedValue.contains('`')) {
                return RcloneConfigValidation.Invalid(
                    "El valor de '$key' en la línea $lineNum usa comillas triples no compatibles con rclone.",
                )
            }

            sections.getValue(section)[key] = value
        }

        if (sections.isEmpty()) {
            return if (requireAtLeastOneRemote) {
                RcloneConfigValidation.Invalid("No se encontraron remotos ([nombre]) en el archivo rclone.conf.")
            } else {
                RcloneConfigValidation.Valid(emptyList())
            }
        }

        val parsed = mutableListOf<ParsedRemoteHeader>()
        for ((name, entries) in sections) {
            val type = entries["type"]?.trim().orEmpty()
            if (type.isEmpty()) {
                return RcloneConfigValidation.Invalid("El remoto '$name' no define el parámetro obligatorio 'type'.")
            }
            parsed += ParsedRemoteHeader(name = name, type = type)
        }

        return RcloneConfigValidation.Valid(parsed)
    }

    fun isLikelyKiwaVaultBackup(bytes: ByteArray): Boolean {
        // KiwaSync PortableExportCipher format starts with version byte 0x01 followed by binary salt/IV/ciphertext
        return bytes.size > 29 && bytes[0] == 1.toByte() && bytes.take(64).any { b ->
            val u = b.toInt() and 0xFF
            u < 0x09 || (u in 0x0E..0x1F)
        }
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }
}
