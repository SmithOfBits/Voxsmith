package com.smithofbits.voxsmith.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoxOwnerPolicyTest {
    @Test
    fun storeIsKeptWhileUiLeaseOrServiceTokenOwnsIt() {
        val leases = VoxLeasePolicy()
        assertFalse(leases.keepStore)

        leases.attachUi()
        leases.attachUi()
        assertTrue(leases.keepStore)
        assertFalse("one UI lease remains", leases.detachUi())
        assertTrue(leases.keepStore)

        assertTrue("single service token can be retained", leases.retainService("token-1"))
        assertFalse("service token keeps the store after the last UI lease", leases.detachUi())
        assertTrue(leases.keepStore)

        assertTrue("releasing the last owner clears the store", leases.releaseService("token-1"))
        assertFalse(leases.keepStore)
    }

    @Test
    fun serviceTokenIsSingleAndStaleReleasesDoNotReleaseANewerGeneration() {
        val leases = VoxLeasePolicy()
        assertTrue(leases.retainService("token-1"))
        assertFalse("a second token cannot take ownership", leases.retainService("token-2"))
        assertTrue("retaining the same token is idempotent", leases.retainService("token-1"))

        assertTrue(leases.releaseService("token-1"))
        assertFalse(leases.keepStore)

        assertTrue(leases.retainService("token-2"))
        assertFalse("stale token release must not clear the current owner", leases.releaseService("token-1"))
        assertTrue(leases.keepStore)
        assertTrue(leases.releaseService("token-2"))
        assertFalse(leases.keepStore)
    }

    @Test
    fun lastUiDetachDoesNotClearWhilePendingOrActiveServiceTokenExists() {
        val leases = VoxLeasePolicy()
        leases.attachUi()
        assertTrue(leases.retainService("pending-token"))
        assertFalse(leases.detachUi())
        assertTrue(leases.keepStore)
        assertTrue(leases.releaseService("pending-token"))
        assertFalse(leases.keepStore)
    }

    @Test
    fun resetClearsAllOwnersForANewInMemoryStore() {
        val leases = VoxLeasePolicy()
        leases.attachUi()
        assertTrue(leases.retainService("token-1"))
        leases.reset()
        assertFalse(leases.keepStore)
        assertTrue(leases.detachUi())
        assertTrue(leases.releaseService("token-1"))
    }

    @Test
    fun backgroundTokenMovesFromPendingToActiveOnceAndRejectsStaleActions() {
        val policy = BackgroundCallPolicy()
        assertNull(policy.token)
        assertTrue(policy.reserve("call-1"))
        assertTrue(policy.matches("call-1"))
        assertTrue(policy.matchesPending("call-1"))
        assertFalse(policy.matchesActive("call-1"))
        assertFalse(policy.reserve("call-2"))

        assertFalse(policy.promote("stale"))
        assertTrue(policy.matchesPending("call-1"))
        assertTrue(policy.promote("call-1"))
        assertTrue(policy.matchesActive("call-1"))
        assertFalse(policy.matchesPending("call-1"))
        assertFalse("promotion happens once", policy.promote("call-1"))
        assertFalse(policy.matches("stale"))
        assertFalse(policy.finish("stale"))
        assertTrue(policy.matchesActive("call-1"))

        assertTrue(policy.finish("call-1"))
        assertNull(policy.token)
        assertFalse(policy.matchesActive("call-1"))
        assertTrue("a new call generation can reserve a fresh token", policy.reserve("call-2"))
    }

    @Test
    fun pendingTokenCanBeCancelledAndNeverPromotedAgain() {
        val policy = BackgroundCallPolicy()
        assertTrue(policy.reserve("pending"))
        assertTrue(policy.finish("pending"))
        assertNull(policy.token)
        assertFalse(policy.promote("pending"))
        assertFalse(policy.matches("pending"))
        assertTrue(policy.reserve("new"))
        assertTrue(policy.matchesPending("new"))
    }

    @Test
    fun currentGetterNeverCreatesTheSharedModel() {
        assertNull(VoxOwners.current)
        assertNull(VoxOwners.current)
    }
}
