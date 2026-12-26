package com.smithofbits.voxsmith.app

/**
 * Main-thread bookkeeping for the shared in-process [VoxOwners] store. The store stays alive
 * while either a retained UI lease or a pending/active background-service token owns it.
 */
internal class VoxLeasePolicy {
    private var uiLeases = 0
    private var serviceToken: String? = null

    val keepStore: Boolean
        get() = uiLeases > 0 || serviceToken != null

    fun attachUi() {
        uiLeases += 1
    }

    /** Returns true when the last owner was released and the shared store must be cleared. */
    fun detachUi(): Boolean {
        if (uiLeases > 0) uiLeases -= 1
        return !keepStore
    }

    fun retainService(token: String): Boolean {
        if (token.isBlank()) return false
        val current = serviceToken
        if (current != null && current != token) return false
        serviceToken = token
        return true
    }

    /** Returns true when the token was the last owner and the shared store must be cleared. */
    fun releaseService(token: String): Boolean {
        if (serviceToken == token) serviceToken = null
        return !keepStore
    }

    fun reset() {
        uiLeases = 0
        serviceToken = null
    }
}

/**
 * Per-call background service token state. There is at most one pending/active background call;
 * a stale token from an older generation never mutates the current one.
 */
internal class BackgroundCallPolicy {
    private var pendingToken: String? = null
    private var activeToken: String? = null

    val token: String?
        get() = pendingToken ?: activeToken
    val activeTokenOrNull: String?
        get() = activeToken

    fun matches(token: String): Boolean = token == pendingToken || token == activeToken
    fun matchesPending(token: String): Boolean = token == pendingToken
    fun matchesActive(token: String): Boolean = token == activeToken

    fun reserve(token: String): Boolean {
        if (token.isBlank()) return false
        if (pendingToken != null || activeToken != null) return false
        pendingToken = token
        return true
    }

    fun promote(token: String): Boolean {
        if (pendingToken != token || activeToken != null) return false
        pendingToken = null
        activeToken = token
        return true
    }

    fun finish(token: String): Boolean = when {
        pendingToken == token -> {
            pendingToken = null
            true
        }
        activeToken == token -> {
            activeToken = null
            true
        }
        else -> false
    }

    fun clear() {
        pendingToken = null
        activeToken = null
    }
}
