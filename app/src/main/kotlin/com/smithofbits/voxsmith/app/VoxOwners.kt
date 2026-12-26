package com.smithofbits.voxsmith.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore

/**
 * Main-thread confined owner of the single in-process [VoxViewModel]. The Activity keeps a
 * retained lease through [VoxLeaseViewModel], while a pending/active background-service token
 * keeps the same store (and ViewModel) alive without retaining any Activity reference.
 * Nothing here is persisted or restored across process death.
 */
internal object VoxOwners {
    private var store: ViewModelStore? = null
    private var model: VoxViewModel? = null
    private val leases = VoxLeasePolicy()
    private var nextLeaseId = 1L
    private val visibleLeases = mutableSetOf<Long>()

    /** Current shared model, if any. Never creates a ViewModel or store. */
    val current: VoxViewModel?
        get() = currentModel()

    fun newLeaseId(): Long = nextLeaseId++

    fun attachUi(application: Application): VoxViewModel {
        val existing = currentModel()
        if (existing != null) {
            leases.attachUi()
            return existing
        }
        val createdStore = ViewModelStore()
        val created = ViewModelProvider(
            createdStore,
            ViewModelProvider.AndroidViewModelFactory.getInstance(application),
        )[VoxViewModel::class.java]
        store = createdStore
        model = created
        leases.attachUi()
        return created
    }

    fun setLeaseVisible(leaseId: Long, visible: Boolean) {
        if (visible) {
            if (visibleLeases.add(leaseId)) {
                currentModel()?.setHostVisible(true)
            }
        } else {
            removeVisibleLease(leaseId)
        }
    }

    fun detachUi(leaseId: Long) {
        removeVisibleLease(leaseId)
        if (leases.detachUi()) clear()
    }

    private fun removeVisibleLease(leaseId: Long) {
        if (!visibleLeases.remove(leaseId)) return
        val current = currentModel() ?: return
        val anyVisible = visibleLeases.isNotEmpty()
        current.setHostVisible(anyVisible)
        if (!anyVisible) current.onHostStopped()
    }

    fun retainService(token: String): Boolean = leases.retainService(token)

    fun releaseService(token: String) {
        if (leases.releaseService(token)) clear()
    }

    private fun currentModel(): VoxViewModel? = if (store != null) model else null

    private fun clear() {
        val oldStore = store
        store = null
        model = null
        leases.reset()
        visibleLeases.clear()
        oldStore?.clear()
    }
}

/**
 * Retained Activity-scoped lease holder. It is kept across configuration changes by the
 * Activity ViewModelStore, attaches to the shared [VoxOwners] store, tracks this lease's
 * started/stopped visibility, and detaches when its Activity ViewModelStore is cleared.
 */
class VoxLeaseViewModel(application: Application) : AndroidViewModel(application) {
    private val leaseId = VoxOwners.newLeaseId()
    private var started = false
    internal val model: VoxViewModel = VoxOwners.attachUi(application)

    internal fun onStarted() {
        if (started) return
        started = true
        VoxOwners.setLeaseVisible(leaseId, true)
    }

    internal fun onStopped() {
        if (!started) return
        started = false
        VoxOwners.setLeaseVisible(leaseId, false)
    }

    override fun onCleared() {
        onStopped()
        VoxOwners.detachUi(leaseId)
    }
}
