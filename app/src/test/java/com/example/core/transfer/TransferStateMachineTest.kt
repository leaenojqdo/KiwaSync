package com.example.core.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferStateMachineTest {

    @Test
    fun deletePending_blockedUnlessAllSafetyGuardsPassAndStateIsVerified() {
        val allGood = GuardContext(
            verificationPassed = true,
            deleteSourceAfterVerify = true,
            canSafDelete = true,
            sourceUnchanged = true,
        )

        // Valid only from VERIFIED with all guards true
        assertTrue(TransferStateMachine.canTransition(TransferState.VERIFIED, TransferState.DELETE_PENDING, allGood))
        assertEquals(
            TransferState.DELETE_PENDING,
            TransferStateMachine.requireTransition(TransferState.VERIFIED, TransferState.DELETE_PENDING, allGood),
        )

        // Must fail if ANY guard flag is false
        assertFalse(
            TransferStateMachine.canTransition(
                TransferState.VERIFIED,
                TransferState.DELETE_PENDING,
                allGood.copy(verificationPassed = false),
            ),
        )
        assertFalse(
            TransferStateMachine.canTransition(
                TransferState.VERIFIED,
                TransferState.DELETE_PENDING,
                allGood.copy(deleteSourceAfterVerify = false),
            ),
        )
        assertFalse(
            TransferStateMachine.canTransition(
                TransferState.VERIFIED,
                TransferState.DELETE_PENDING,
                allGood.copy(canSafDelete = false),
            ),
        )
        assertFalse(
            TransferStateMachine.canTransition(
                TransferState.VERIFIED,
                TransferState.DELETE_PENDING,
                allGood.copy(sourceUnchanged = false),
            ),
        )

        // Must fail from any state other than VERIFIED
        TransferState.entries.filter { it != TransferState.VERIFIED }.forEach { state ->
            assertFalse(
                "Expected DELETE_PENDING to be blocked from $state",
                TransferStateMachine.canTransition(state, TransferState.DELETE_PENDING, allGood),
            )
        }
    }

    @Test
    fun verifiedToCompleted_onlyAllowedWhenKeepingOriginal() {
        val keepOriginal = GuardContext(
            verificationPassed = true,
            deleteSourceAfterVerify = false,
            canSafDelete = true,
            sourceUnchanged = true,
        )
        assertTrue(TransferStateMachine.canTransition(TransferState.VERIFIED, TransferState.COMPLETED, keepOriginal))

        val deleteOptIn = keepOriginal.copy(deleteSourceAfterVerify = true)
        assertFalse(TransferStateMachine.canTransition(TransferState.VERIFIED, TransferState.COMPLETED, deleteOptIn))

        val unverified = keepOriginal.copy(verificationPassed = false)
        assertFalse(TransferStateMachine.canTransition(TransferState.VERIFIED, TransferState.COMPLETED, unverified))
    }

    @Test
    fun recoveryStateFor_mapsInFlightStatesSafelyWithoutDeletingOrCompleting() {
        assertEquals(TransferState.DISCOVERED, TransferStateMachine.recoveryStateFor(TransferState.STAGING, false))
        assertEquals(TransferState.DISCOVERED, TransferStateMachine.recoveryStateFor(TransferState.STAGING, true))
        assertEquals(TransferState.STAGED, TransferStateMachine.recoveryStateFor(TransferState.STAGED, true))
        assertEquals(TransferState.DISCOVERED, TransferStateMachine.recoveryStateFor(TransferState.STAGED, false))
        assertEquals(TransferState.UPLOADED_UNVERIFIED, TransferStateMachine.recoveryStateFor(TransferState.UPLOADING, true))
        assertEquals(TransferState.UPLOADED_UNVERIFIED, TransferStateMachine.recoveryStateFor(TransferState.DELETE_PENDING, false))
        assertEquals(TransferState.COMPLETED, TransferStateMachine.recoveryStateFor(TransferState.COMPLETED, false))
        assertEquals(TransferState.FAILED, TransferStateMachine.recoveryStateFor(TransferState.FAILED, false))
    }

    @Test
    fun resolveConflictPath_handlesSkipRenameOverwriteAndFail() {
        val existing = setOf("photos/IMG_001.jpg", "photos/IMG_001_kiwa(1).jpg")

        // No conflict -> always proceed as-is
        val fresh = TransferStateMachine.resolveConflictPath("photos/IMG_002.jpg", existing, ConflictPolicy.FAIL)
        assertEquals(ConflictResolution.Proceed("photos/IMG_002.jpg"), fresh)

        // Conflict with SKIP
        val skipped = TransferStateMachine.resolveConflictPath("photos/IMG_001.jpg", existing, ConflictPolicy.SKIP)
        assertTrue(skipped is ConflictResolution.Skip)

        // Conflict with OVERWRITE
        val overwritten = TransferStateMachine.resolveConflictPath("photos/IMG_001.jpg", existing, ConflictPolicy.OVERWRITE)
        assertEquals(ConflictResolution.Proceed("photos/IMG_001.jpg"), overwritten)

        // Conflict with FAIL
        val failed = TransferStateMachine.resolveConflictPath("photos/IMG_001.jpg", existing, ConflictPolicy.FAIL)
        assertTrue(failed is ConflictResolution.Fail)

        // Conflict with RENAME avoids existing _kiwa(1) collision and picks _kiwa(2)
        val renamed = TransferStateMachine.resolveConflictPath("photos/IMG_001.jpg", existing, ConflictPolicy.RENAME)
        assertEquals(ConflictResolution.Proceed("photos/IMG_001_kiwa(2).jpg"), renamed)
    }

    @Test
    fun completedState_isTerminalAndAcceptsNoOutgoingTransitions() {
        val guard = GuardContext(
            verificationPassed = true,
            deleteSourceAfterVerify = true,
            canSafDelete = true,
            sourceUnchanged = true,
        )
        TransferState.entries.forEach { target ->
            assertFalse(TransferStateMachine.canTransition(TransferState.COMPLETED, target, guard))
        }
    }
}
