package com.example.core.serve

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

data class ServerValidationResult(
    val errors: List<String>,
    val warnings: List<String>,
) {
    val isValid: Boolean get() = errors.isEmpty()
}

/**
 * Pure validation utilities for local server addresses, port conflicts,
 * authentication requirements, and network exposure warnings.
 */
object ServerValidator {
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535

    private val ipv4Regex = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

    fun isValidIpLiteral(raw: String): Boolean {
        val addr = raw.trim().trim('[', ']')
        if (addr.isEmpty()) return false
        val ipv4Match = ipv4Regex.matchEntire(addr)
        if (ipv4Match != null) {
            return ipv4Match.groupValues.drop(1).all { octet ->
                val value = octet.toIntOrNull()
                value != null && value in 0..255
            }
        }
        // Only allow literal IPv6 (contains ':'), never arbitrary DNS hostnames that could trigger lookups.
        if (!addr.contains(':')) return false
        if (addr.any { !it.isDigit() && it.lowercaseChar() !in 'a'..'f' && it != ':' && it != '.' }) {
            return false
        }
        return runCatching { InetAddress.getByName(addr) }.isSuccess
    }

    fun isLoopbackAddress(raw: String): Boolean {
        val addr = raw.trim().trim('[', ']')
        if (addr == "127.0.0.1" || addr == "::1" || addr == "0:0:0:0:0:0:0:1") return true
        val ipv4Match = ipv4Regex.matchEntire(addr)
        if (ipv4Match != null) {
            return ipv4Match.groupValues[1].toIntOrNull() == 127
        }
        return false
    }

    fun isWildcardAddress(raw: String): Boolean {
        val addr = raw.trim().trim('[', ']')
        return addr == "0.0.0.0" || addr == "::" || addr == "0:0:0:0:0:0:0:0"
    }

    fun isNonLoopbackAddress(raw: String): Boolean = !isLoopbackAddress(raw)

    /**
     * Checks whether binding two servers would collide on address:port.
     * Wildcard binds (`0.0.0.0` or `::`) collide with any IP on the same port.
     */
    fun addressesConflict(addrA: String, portA: Int, addrB: String, portB: Int): Boolean {
        if (portA != portB) return false
        val a = addrA.trim().trim('[', ']')
        val b = addrB.trim().trim('[', ']')
        if (a.equals(b, ignoreCase = true)) return true
        return isWildcardAddress(a) || isWildcardAddress(b)
    }

    fun validate(
        candidate: LocalServerConfig,
        existingServers: List<LocalServerConfig>,
        pendingPassword: CharArray? = null,
        availableRemotes: Set<String>? = null,
    ): ServerValidationResult {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        if (candidate.name.trim().isEmpty()) {
            errors += "Introduce un nombre para identificar el servidor."
        } else if (candidate.name.trim().length > 60) {
            errors += "El nombre no debe superar los 60 caracteres."
        }

        if (!candidate.protocol.implementedInKiwaSync) {
            errors += "El protocolo ${candidate.protocol.displayName} todavía no está habilitado."
        }

        if (!isValidIpLiteral(candidate.listenAddress)) {
            errors += "Dirección de escucha inválida. Usa 127.0.0.1, una IP local válida o 0.0.0.0."
        }

        if (candidate.port !in MIN_PORT..MAX_PORT) {
            errors += "El puerto debe estar entre $MIN_PORT y $MAX_PORT (Android no permite puertos privilegiados sin root)."
        }

        val conflict = existingServers.firstOrNull { other ->
            other.id != candidate.id &&
                addressesConflict(other.listenAddress, other.port, candidate.listenAddress, candidate.port)
        }
        if (conflict != null) {
            errors += "Conflicto de puerto ${candidate.port} con el servidor '${conflict.name}' (${conflict.listenAddress})."
        }

        // Target validation via official ServeTargetBuilder
        ServeTargetBuilder.buildFsTarget(candidate).onFailure { err ->
            errors += err.message ?: "Origen de contenido no válido."
        }

        if (availableRemotes != null && availableRemotes.isNotEmpty()) {
            when (candidate.targetMode) {
                ServeTargetMode.SINGLE_REMOTE -> {
                    val clean = candidate.remoteName.trim().trimEnd(':')
                    if (clean.isNotEmpty() && clean !in availableRemotes) {
                        errors += "El remoto '$clean' no existe en la configuración activa."
                    }
                }
                ServeTargetMode.GROUPING_COMBINE, ServeTargetMode.GROUPING_UNION -> {
                    val missing = candidate.sources
                        .map { it.remoteName.trim().trimEnd(':') }
                        .filter { it.isNotEmpty() && it !in availableRemotes }
                        .distinct()
                    if (missing.isNotEmpty()) {
                        errors += "Remotos no encontrados en la configuración activa: ${missing.joinToString(", ")}."
                    }
                }
            }
        }

        if (candidate.authEnabled) {
            if (!candidate.protocol.supportsBasicAuth) {
                errors += "El protocolo ${candidate.protocol.displayName} no admite autenticación básica."
            }
            if (candidate.authUsername.trim().isEmpty()) {
                errors += "Introduce un nombre de usuario para la autenticación."
            }
            val hasNewPassword = pendingPassword != null && pendingPassword.isNotEmpty()
            if (!hasNewPassword && !candidate.hasStoredPassword) {
                errors += "Introduce una contraseña o desactiva la autenticación."
            }
        }

        if (candidate.protocol == ServerProtocol.DLNA) {
            if (isValidIpLiteral(candidate.listenAddress)) {
                val cleanIp = candidate.listenAddress.trim().trim('[', ']')
                val isAllowedLan = isLoopbackAddress(cleanIp) ||
                    isWildcardAddress(cleanIp) ||
                    NetworkAddressProvider.isPrivateIpv4(cleanIp)
                if (!isAllowedLan) {
                    errors += "DLNA solo se permite en redes locales privadas (RFC1918), 0.0.0.0 (LAN) o 127.0.0.1 para pruebas."
                }
            }
            if (candidate.dlnaAnnounceIntervalSec !in 30..3600) {
                errors += "El intervalo de anuncio SSDP debe estar entre 30 y 3600 segundos."
            }
            val dupFriendly = existingServers.firstOrNull { other ->
                other.id != candidate.id &&
                    other.protocol == ServerProtocol.DLNA &&
                    other.effectiveDlnaFriendlyName.equals(candidate.effectiveDlnaFriendlyName, ignoreCase = true)
            }
            if (dupFriendly != null) {
                warnings += "Otro servidor DLNA ('${dupFriendly.name}') usa el mismo nombre visible; usa nombres distintos para evitar colisión de UUID en rclone."
            }
            if (isLoopbackAddress(candidate.listenAddress)) {
                warnings += "DLNA en 127.0.0.1 solo sirve para pruebas locales; los televisores necesitan tu IP Wi-Fi/LAN."
            } else {
                warnings += "Aviso DLNA: cualquier televisor o dispositivo en la misma red local podrá explorar y reproducir el contenido compartido (solo lectura, sin contraseña)."
            }
        } else if (isValidIpLiteral(candidate.listenAddress) && isNonLoopbackAddress(candidate.listenAddress)) {
            warnings += if (!candidate.authEnabled) {
                "Advertencia de seguridad: escuchando fuera de 127.0.0.1 sin contraseña. Cualquier dispositivo en la misma red podrá acceder al contenido."
            } else {
                "Aviso: el servidor será accesible desde tu red local en el puerto ${candidate.port} mediante HTTP sin cifrar (TLS). Úsalo solo en redes de confianza."
            }
        }

        if (!candidate.effectiveReadOnly) {
            warnings += "Modo lectura y escritura activado: las aplicaciones conectadas podrán crear, modificar o borrar archivos en el remoto."
        }

        return ServerValidationResult(errors = errors, warnings = warnings)
    }

    /**
     * Checks whether the OS currently lets us bind [address]:[port] (detects external port conflicts).
     */
    fun isSocketBindable(address: String, port: Int): Boolean = runCatching {
        val clean = address.trim().trim('[', ']')
        ServerSocket().use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(clean), port), 1)
            true
        }
    }.getOrDefault(false)
}
