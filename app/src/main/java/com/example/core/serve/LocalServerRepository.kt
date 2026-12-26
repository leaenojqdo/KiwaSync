package com.example.core.serve

import com.example.data.db.LocalServerDao
import com.example.data.db.LocalServerEntity
import com.example.data.db.LocalServerWithSources
import com.example.data.db.ServerSourceEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Persists local server configurations in Room while sealing passwords
 * exclusively inside [ServerCredentialStore] (AndroidKeyStore AES-256-GCM).
 */
class LocalServerRepository(
    private val dao: LocalServerDao,
    private val credentialStore: ServerCredentialStore,
) {
    fun observeServers(): Flow<List<LocalServerConfig>> =
        dao.observeAllWithSources().map { list -> list.map(::toDomain) }

    suspend fun getAllServers(): List<LocalServerConfig> = withContext(Dispatchers.IO) {
        dao.getAllWithSources().map(::toDomain)
    }

    suspend fun findServer(id: Long): LocalServerConfig? = withContext(Dispatchers.IO) {
        dao.findWithSourcesById(id)?.let(::toDomain)
    }

    suspend fun saveServer(
        config: LocalServerConfig,
        newPassword: CharArray? = null,
        clearPassword: Boolean = false,
    ): Result<Long> = withContext(Dispatchers.IO) {
        try {
            runCatching {
                val existing = if (config.id > 0) dao.findWithSourcesById(config.id)?.server else null
                val sealedPassword: ByteArray? = when {
                    !config.authEnabled || clearPassword -> null
                    newPassword != null && newPassword.isNotEmpty() -> credentialStore.seal(newPassword)
                    else -> existing?.authPasswordEnc
                }
                val now = System.currentTimeMillis()
                val entity = LocalServerEntity(
                    id = config.id,
                    name = config.name.trim(),
                    protocol = config.protocol.rcloneType,
                    targetMode = config.targetMode.storageValue,
                    remoteName = config.remoteName.trim().trimEnd(':'),
                    remotePath = ServeTargetBuilder.sanitizeRelativeRemotePath(config.remotePath),
                    listenAddress = config.listenAddress.trim().trim('[', ']'),
                    port = config.port,
                    readOnly = config.effectiveReadOnly,
                    authEnabled = config.authEnabled && config.protocol.supportsBasicAuth,
                    authUsername = if (config.authEnabled) config.authUsername.trim() else "",
                    authPasswordEnc = sealedPassword,
                    vfsCachePreset = config.vfsCachePreset.storageValue,
                    dlnaUuid = existing?.dlnaUuid?.takeIf { it.isNotBlank() }
                        ?: config.dlnaUuid.takeIf { it.isNotBlank() }
                        ?: com.example.core.dlna.DlnaDeviceXml.generateStableUuid(),
                    dlnaFriendlyName = config.dlnaFriendlyName.trim(),
                    dlnaInterfaceName = config.dlnaInterfaceName.trim(),
                    dlnaAnnounceIntervalSec = config.dlnaAnnounceIntervalSec.coerceIn(30, 3600),
                    createdAt = existing?.createdAt ?: now,
                    updatedAt = now,
                )
                val sourceEntities = if (config.targetMode == ServeTargetMode.SINGLE_REMOTE) {
                    emptyList()
                } else {
                    config.sources.mapIndexed { index, src ->
                        ServerSourceEntity(
                            serverId = config.id,
                            mountName = src.mountName.trim().trim('/'),
                            remoteName = src.remoteName.trim().trimEnd(':'),
                            remotePath = ServeTargetBuilder.sanitizeRelativeRemotePath(src.remotePath),
                            sortOrder = index,
                        )
                    }
                }
                dao.saveWithSources(entity, sourceEntities)
            }
        } finally {
            newPassword?.fill('\u0000')
        }
    }

    suspend fun unsealPassword(serverId: Long): Result<CharArray?> = withContext(Dispatchers.IO) {
        val entity = dao.findWithSourcesById(serverId)?.server
            ?: return@withContext Result.failure(IllegalStateException("Servidor no encontrado."))
        val blob = entity.authPasswordEnc ?: return@withContext Result.success(null)
        credentialStore.unseal(blob).map { it }
    }

    suspend fun deleteServer(serverId: Long) = withContext(Dispatchers.IO) {
        dao.deleteById(serverId)
    }

    private fun toDomain(row: LocalServerWithSources): LocalServerConfig {
        val s = row.server
        val sources = row.sources
            .sortedBy { it.sortOrder }
            .map {
                ServerSource(
                    id = it.id,
                    mountName = it.mountName,
                    remoteName = it.remoteName,
                    remotePath = it.remotePath,
                )
            }
        return LocalServerConfig(
            id = s.id,
            name = s.name,
            protocol = ServerProtocol.fromStorage(s.protocol),
            targetMode = ServeTargetMode.fromStorage(s.targetMode),
            remoteName = s.remoteName,
            remotePath = s.remotePath,
            sources = sources,
            listenAddress = s.listenAddress,
            port = s.port,
            readOnly = s.readOnly,
            authEnabled = s.authEnabled,
            authUsername = s.authUsername,
            hasStoredPassword = s.authPasswordEnc != null && s.authPasswordEnc.isNotEmpty(),
            vfsCachePreset = VfsCachePreset.fromStorage(s.vfsCachePreset),
            dlnaUuid = s.dlnaUuid,
            dlnaFriendlyName = s.dlnaFriendlyName,
            dlnaInterfaceName = s.dlnaInterfaceName,
            dlnaAnnounceIntervalSec = s.dlnaAnnounceIntervalSec,
            createdAt = s.createdAt,
            updatedAt = s.updatedAt,
        )
    }
}
