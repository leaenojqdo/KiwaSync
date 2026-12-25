package com.example.core.transfer

enum class TransferState {
    DISCOVERED,
    STAGING,
    STAGED,
    UPLOADING,
    UPLOADED_UNVERIFIED,
    VERIFIED,
    DELETE_PENDING,
    COMPLETED,
    FAILED,
    RETAINED,
    ;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == RETAINED

    val isInFlight: Boolean
        get() = this == STAGING || this == UPLOADING || this == DELETE_PENDING
}

enum class TransferDirection {
    LOCAL_TO_REMOTE,
    REMOTE_TO_LOCAL,
    REMOTE_TO_REMOTE,
    SYNC,
}

enum class ConflictPolicy(val storageValue: String, val label: String) {
    SKIP("skip", "Omitir existente"),
    RENAME("rename", "Renombrar copia"),
    OVERWRITE("overwrite", "Sobrescribir"),
    FAIL("fail", "Fallar si existe"),
    ;

    companion object {
        fun fromStorage(value: String?): ConflictPolicy =
            entries.firstOrNull { it.storageValue == value } ?: SKIP
    }
}

data class GuardContext(
    val verificationPassed: Boolean,
    val deleteSourceAfterVerify: Boolean,
    val canSafDelete: Boolean,
    val sourceUnchanged: Boolean = true,
)

/**
 * Pure, strictly enforced state machine governing KiwaSync's safe archive & transfer pipeline.
 *
 * Core safety invariant:
 * A transition to [TransferState.DELETE_PENDING] is IMPOSSIBLE unless:
 *  - current state is [TransferState.VERIFIED]
 *  - [GuardContext.verificationPassed] is true
 *  - [GuardContext.deleteSourceAfterVerify] is true
 *  - [GuardContext.canSafDelete] is true
 *  - [GuardContext.sourceUnchanged] is true
 */
object TransferStateMachine {

    private val allowedTransitions: Map<TransferState, Set<TransferState>> = mapOf(
        TransferState.DISCOVERED to setOf(
            TransferState.STAGING,
            TransferState.UPLOADING,
            TransferState.RETAINED,
            TransferState.FAILED,
        ),
        TransferState.STAGING to setOf(
            TransferState.STAGED,
            TransferState.DISCOVERED,
            TransferState.RETAINED,
            TransferState.FAILED,
        ),
        TransferState.STAGED to setOf(
            TransferState.UPLOADING,
            TransferState.UPLOADED_UNVERIFIED,
            TransferState.DISCOVERED,
            TransferState.RETAINED,
            TransferState.FAILED,
        ),
        TransferState.UPLOADING to setOf(
            TransferState.UPLOADED_UNVERIFIED,
            TransferState.FAILED,
            TransferState.RETAINED,
        ),
        TransferState.UPLOADED_UNVERIFIED to setOf(
            TransferState.VERIFIED,
            TransferState.STAGED,
            TransferState.DISCOVERED,
            TransferState.RETAINED,
            TransferState.FAILED,
        ),
        TransferState.VERIFIED to setOf(
            TransferState.DELETE_PENDING,
            TransferState.COMPLETED,
            TransferState.RETAINED,
        ),
        TransferState.DELETE_PENDING to setOf(
            TransferState.COMPLETED,
            TransferState.UPLOADED_UNVERIFIED,
            TransferState.RETAINED,
            TransferState.FAILED,
        ),
        TransferState.FAILED to setOf(
            TransferState.DISCOVERED,
            TransferState.STAGED,
            TransferState.UPLOADED_UNVERIFIED,
        ),
        TransferState.RETAINED to setOf(
            TransferState.DISCOVERED,
            TransferState.UPLOADED_UNVERIFIED,
        ),
        TransferState.COMPLETED to emptySet(),
    )

    fun canTransition(
        from: TransferState,
        to: TransferState,
        guard: GuardContext,
    ): Boolean {
        if (to !in (allowedTransitions[from] ?: emptySet())) return false
        if (to == TransferState.DELETE_PENDING) {
            return from == TransferState.VERIFIED &&
                guard.verificationPassed &&
                guard.deleteSourceAfterVerify &&
                guard.canSafDelete &&
                guard.sourceUnchanged
        }
        if (from == TransferState.VERIFIED && to == TransferState.COMPLETED) {
            // Completing directly from VERIFIED is safe only when original is kept (no deletion)
            return guard.verificationPassed && !guard.deleteSourceAfterVerify
        }
        return true
    }

    fun requireTransition(
        from: TransferState,
        to: TransferState,
        guard: GuardContext,
    ): TransferState {
        check(canTransition(from, to, guard)) {
            "Transición ilegal de estado: $from -> $to (verified=${guard.verificationPassed}, deleteOptIn=${guard.deleteSourceAfterVerify}, canSafDelete=${guard.canSafDelete}, unchanged=${guard.sourceUnchanged})"
        }
        return to
    }

    /**
     * Maps interrupted states after crash, kill, reboot, or network drop to safe idempotent recovery states.
     * Never jumps directly to DELETE_PENDING or COMPLETED.
     */
    fun recoveryStateFor(state: TransferState, stagedFileExistsAndIntact: Boolean): TransferState = when (state) {
        TransferState.STAGING -> TransferState.DISCOVERED
        TransferState.STAGED -> if (stagedFileExistsAndIntact) TransferState.STAGED else TransferState.DISCOVERED
        TransferState.UPLOADING -> TransferState.UPLOADED_UNVERIFIED
        TransferState.DELETE_PENDING -> TransferState.UPLOADED_UNVERIFIED
        else -> state
    }

    /**
     * Resolves how to proceed when a remote target object already exists.
     */
    fun resolveConflictPath(
        desiredRelativePath: String,
        existingPaths: Set<String>,
        policy: ConflictPolicy,
    ): ConflictResolution {
        if (desiredRelativePath !in existingPaths) {
            return ConflictResolution.Proceed(desiredRelativePath)
        }
        return when (policy) {
            ConflictPolicy.SKIP -> ConflictResolution.Skip("El archivo ya existe en el destino (política: Omitir).")
            ConflictPolicy.OVERWRITE -> ConflictResolution.Proceed(desiredRelativePath)
            ConflictPolicy.FAIL -> ConflictResolution.Fail("Conflicto: ya existe '$desiredRelativePath' en el destino.")
            ConflictPolicy.RENAME -> {
                val candidate = generateRenamedPath(desiredRelativePath, existingPaths)
                ConflictResolution.Proceed(candidate)
            }
        }
    }

    private fun generateRenamedPath(path: String, existingPaths: Set<String>): String {
        val lastSlash = path.lastIndexOf('/')
        val dir = if (lastSlash >= 0) path.substring(0, lastSlash + 1) else ""
        val fileName = if (lastSlash >= 0) path.substring(lastSlash + 1) else path
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""

        var counter = 1
        while (counter < 10_000) {
            val candidate = "$dir${base}_kiwa($counter)$ext"
            if (candidate !in existingPaths) return candidate
            counter++
        }
        return "$dir${base}_${System.currentTimeMillis()}$ext"
    }
}

sealed interface ConflictResolution {
    data class Proceed(val resolvedRemotePath: String) : ConflictResolution
    data class Skip(val reason: String) : ConflictResolution
    data class Fail(val reason: String) : ConflictResolution
}
