package com.smithofbits.voxsmith.app

import android.Manifest
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import com.smithofbits.voxsmith.core.CallState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Foreground promotion and notification lifetime for one active background call token. The
 * main-confined [VoxOwners] store supplies the existing ViewModel; this service never creates
 * one. Foreground promotion happens synchronously in [onStartCommand] before callbacks start
 * capture, and the bounded confirmation loop waits until [CallNotification.posted] is true.
 */
class CallService : Service() {
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var lastStartId = -1
    private var destroyed = false
    private var activeToken: String? = null
    private var activeOwner: VoxViewModel? = null
    private var promoted = false
    private var updater: CallNotificationUpdatePolicy? = null

    private var tokenJob: Job? = null
    private var confirmJob: Job? = null
    private var callJob: Job? = null
    private var flushJob: Job? = null

    private var receiverRegistered = false
    private var watchingMic = false

    private val notificationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val value = intent ?: return
            val action = value.action ?: return
            val channelId = value.getStringExtra(
                NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID,
            )
            if (!CallServicePolicy.relevantNotificationBroadcast(
                    action = action,
                    channelId = channelId,
                    targetChannelId = CallNotification.CHANNEL_ID,
                )
            ) return
            if (destroyed) return
            val token = activeToken ?: return
            revalidateActive(token)
        }
    }

    private val micOpListener = object : AppOpsManager.OnOpChangedListener {
        override fun onOpChanged(op: String?, packageName: String?) {
            if (op != AppOpsManager.OPSTR_RECORD_AUDIO) return
            if (packageName != null && packageName != this@CallService.packageName) return
            mainHandler.post {
                if (destroyed) return@post
                val token = activeToken ?: return@post
                revalidateActive(token)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (destroyed) return Service.START_NOT_STICKY
        val requested = intent?.getStringExtra(EXTRA_TOKEN)?.takeIf { it.isNotBlank() }
        val owner = VoxOwners.current
        when (CallServicePolicy.startDecision(
            requested = requested,
            owner = owner?.backgroundToken?.value,
            active = activeToken,
        )) {
            CallStartDecision.Stale,
            CallStartDecision.Duplicate -> {
                val active = activeToken
                if (active != null) revalidateActive(active) else shutdownActive()
            }
            is CallStartDecision.Start -> {
                if (requested != null && owner != null) {
                    startSession(requested, owner)
                } else {
                    shutdownActive()
                }
            }
        }
        return Service.START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val owner = activeOwner
        val token = CallServicePolicy.taskRemovalTarget(
            activeToken = activeToken,
            activeOwnerToken = owner?.backgroundToken?.value,
            sameOwner = owner != null && VoxOwners.current === owner,
        )
        var failure: Throwable? = null
        if (owner != null && token != null) {
            try {
                owner.control(token, CallControl.END)
            } catch (t: Throwable) {
                failure = t
            }
        }
        shutdownActive()
        try {
            super.onTaskRemoved(rootIntent)
        } finally {
            failure?.let { throw it }
        }
    }

    override fun onDestroy() {
        destroyed = true
        val token = activeToken
        val owner = activeOwner
        var failure: Throwable? = null
        shutdownActive(stopService = false)
        if (token != null) {
            val current = VoxOwners.current
            if (current != null && current === owner && current.backgroundToken.value == token) {
                try {
                    current.serviceLost(token, CallServiceLoss.SERVICE_STOPPED)
                } catch (t: Throwable) {
                    failure = t
                }
            }
        }
        mainHandler.removeCallbacksAndMessages(null)
        mainScope.cancel()
        super.onDestroy()
        failure?.let { throw it }
    }

    private fun startSession(token: String, owner: VoxViewModel) {
        if (destroyed || VoxOwners.current !== owner || owner.backgroundToken.value != token) {
            shutdownActive()
            return
        }
        shutdownActive(stopService = false)
        activeToken = token
        activeOwner = owner

        val loss = dependencyLoss()
        if (loss != null) {
            failAndShutdown(token, loss)
            return
        }

        val notification: Notification
        val initialKey: CallNotificationDisplay
        try {
            initialKey = CallNotification.display(CallServicePolicy.INITIAL_CONNECTING_STATE)
            notification = CallNotification.build(
                this,
                token,
                CallServicePolicy.INITIAL_CONNECTING_STATE,
            )
        } catch (_: Exception) {
            failAndShutdown(token, CallServiceLoss.NOTIFICATION_FAILED)
            return
        }

        try {
            startForeground(
                CallNotification.ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } catch (_: Exception) {
            failAndShutdown(token, CallServiceLoss.PROMOTION_REJECTED)
            return
        }
        promoted = true
        updater = CallNotificationUpdatePolicy().also {
            it.markPosted(initialKey, SystemClock.elapsedRealtime())
        }

        if (!registerMonitors()) {
            failAndShutdown(token, CallServiceLoss.MONITOR_FAILED)
            return
        }
        startObservers(token, owner)
    }

    private fun startObservers(token: String, owner: VoxViewModel) {
        tokenJob = mainScope.launch {
            owner.backgroundToken.collect { value ->
                if (activeToken != token) return@collect
                if (value == token && VoxOwners.current === owner) return@collect
                shutdownActive()
            }
        }
        confirmJob = mainScope.launch { confirmAndReady(token, owner) }
    }

    private suspend fun confirmAndReady(token: String, owner: VoxViewModel) {
        val startedAt = SystemClock.elapsedRealtime()
        while (true) {
            if (!isActiveSession(token, owner)) {
                if (activeToken == token) shutdownActive()
                return
            }
            revalidateActive(token)
            if (activeToken != token) return

            if (notificationPosted(token)) {
                if (!isActiveSession(token, owner)) {
                    if (activeToken == token) shutdownActive()
                    return
                }
                val accepted = try {
                    owner.serviceReady(token)
                } catch (_: Exception) {
                    false
                }
                if (activeToken != token) return
                if (!accepted) {
                    failAndShutdown(token, CallServiceLoss.START_FAILED)
                    return
                }
                if (!isActiveSession(token, owner)) {
                    if (activeToken == token) shutdownActive()
                    return
                }
                confirmJob = null
                startCallObserver(token, owner)
                return
            }

            when (val step = CallServicePolicy.confirmStep(
                SystemClock.elapsedRealtime() - startedAt,
            )) {
                ConfirmDecision.TimedOut -> {
                    failAndShutdown(token, CallServiceLoss.NOTIFICATION_TIMEOUT)
                    return
                }
                is ConfirmDecision.Retry -> delay(step.delayMs)
            }
        }
    }

    private fun startCallObserver(token: String, owner: VoxViewModel) {
        callJob = mainScope.launch {
            owner.call.collect { state ->
                if (!checkSession(token, owner)) return@collect
                if (!state.active) {
                    cancelFlush()
                    return@collect
                }
                submitCallState(token, owner, state)
            }
        }
    }

    private fun checkSession(token: String, owner: VoxViewModel): Boolean {
        if (activeToken != token) return false
        if (isActiveSession(token, owner)) return true
        shutdownActive()
        return false
    }

    private fun submitCallState(token: String, owner: VoxViewModel, state: CallState) {
        if (activeToken != token) return
        val key = try {
            CallNotification.display(state)
        } catch (_: Exception) {
            failAndShutdown(token, CallServiceLoss.UPDATE_FAILED)
            return
        }
        val policy = updater ?: return
        when (val decision = policy.onDisplay(key, SystemClock.elapsedRealtime())) {
            DisplayUpdateDecision.None -> cancelFlush()
            DisplayUpdateDecision.PostNow -> {
                cancelFlush()
                if (!ensureActive(token)) return
                postNotification(token, state)
            }
            is DisplayUpdateDecision.Schedule ->
                scheduleFlush(token, owner, decision.delayMs)
        }
    }

    private fun scheduleFlush(token: String, owner: VoxViewModel, delayMs: Long) {
        if (activeToken != token || activeOwner !== owner) return
        if (flushJob?.isActive == true) return
        flushJob = mainScope.launch {
            delay(delayMs)
            refreshLatest(token, owner)
        }
    }

    private fun refreshLatest(token: String, owner: VoxViewModel) {
        if (activeToken != token || activeOwner !== owner) return
        flushJob = null
        if (!checkSession(token, owner)) return
        val state = owner.call.value
        if (!state.active) return
        submitCallState(token, owner, state)
    }

    private fun cancelFlush() {
        flushJob?.cancel()
        flushJob = null
    }

    private fun postNotification(token: String, state: CallState) {
        if (activeToken != token) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            failAndShutdown(token, CallServiceLoss.NOTIFICATIONS)
            return
        }
        if (!notificationPosted(token)) {
            failAndShutdown(token, CallServiceLoss.NOTIFICATION_GONE)
            return
        }
        val notification = try {
            CallNotification.build(this, token, state)
        } catch (_: Exception) {
            failAndShutdown(token, CallServiceLoss.UPDATE_FAILED)
            return
        }
        if (activeToken != token) return
        val manager = try {
            getSystemService(NotificationManager::class.java)
        } catch (_: Exception) {
            null
        }
        if (manager == null) {
            failAndShutdown(token, CallServiceLoss.UPDATE_FAILED)
            return
        }
        try {
            manager.notify(CallNotification.ID, notification)
        } catch (_: Exception) {
            failAndShutdown(token, CallServiceLoss.UPDATE_FAILED)
        }
    }

    private fun ensureActive(token: String): Boolean {
        revalidateActive(token)
        return activeToken == token
    }

    private fun isActiveSession(token: String, owner: VoxViewModel): Boolean =
        activeToken == token && activeOwner === owner &&
            VoxOwners.current === owner && owner.backgroundToken.value == token

    private fun revalidateActive(token: String) {
        if (activeToken != token) return
        val owner = activeOwner
        val current = VoxOwners.current
        if (owner == null || current !== owner || current.backgroundToken.value != token) {
            shutdownActive()
            return
        }
        val loss = dependencyLoss()
        if (loss != null) failAndShutdown(token, loss)
    }

    private fun dependencyLoss(): CallServiceLoss? {
        if (!notificationAvailable()) return CallServiceLoss.NOTIFICATIONS
        if (!hasMicAccess()) return CallServiceLoss.MICROPHONE
        return null
    }

    private fun notificationAvailable(): Boolean = try {
        CallNotification.available(this, false)
    } catch (_: Exception) {
        false
    }

    private fun notificationPosted(token: String): Boolean = try {
        CallNotification.posted(this, token)
    } catch (_: Exception) {
        false
    }

    private fun hasMicAccess(): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        val ops = try {
            getSystemService(AppOpsManager::class.java)
        } catch (_: Exception) {
            null
        }
        if (ops == null) return false
        return try {
            val mode = ops.checkOpNoThrow(
                AppOpsManager.OPSTR_RECORD_AUDIO,
                Process.myUid(),
                packageName,
            )
            mode == AppOpsManager.MODE_ALLOWED ||
                mode == AppOpsManager.MODE_FOREGROUND ||
                mode == AppOpsManager.MODE_DEFAULT
        } catch (_: Exception) {
            false
        }
    }

    private fun registerMonitors(): Boolean {
        val filter = IntentFilter().apply {
            addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
            addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
            addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_GROUP_BLOCK_STATE_CHANGED)
        }
        try {
            registerReceiver(
                notificationReceiver,
                filter,
                null,
                mainHandler,
                Context.RECEIVER_NOT_EXPORTED,
            )
        } catch (_: Exception) {
            return false
        }
        receiverRegistered = true
        val ops = try {
            getSystemService(AppOpsManager::class.java)
        } catch (_: Exception) {
            null
        }
        if (ops == null) return false
        return try {
            ops.startWatchingMode(
                AppOpsManager.OPSTR_RECORD_AUDIO,
                packageName,
                micOpListener,
            )
            watchingMic = true
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun unregisterMonitors() {
        if (receiverRegistered) {
            receiverRegistered = false
            try {
                unregisterReceiver(notificationReceiver)
            } catch (_: Exception) {
            }
        }
        if (watchingMic) {
            watchingMic = false
            try {
                getSystemService(AppOpsManager::class.java)?.stopWatchingMode(micOpListener)
            } catch (_: Exception) {
            }
        }
    }

    private fun failAndShutdown(token: String, loss: CallServiceLoss) {
        if (activeToken != token) return
        val owner = activeOwner
        val current = VoxOwners.current
        var failure: Throwable? = null
        if (owner != null && current === owner && owner.backgroundToken.value == token) {
            try {
                owner.serviceLost(token, loss)
            } catch (t: Throwable) {
                failure = t
            }
        }
        shutdownActive()
        failure?.let { throw it }
    }

    private fun shutdownActive(stopService: Boolean = true) {
        activeToken = null
        activeOwner = null
        confirmJob?.cancel()
        confirmJob = null
        tokenJob?.cancel()
        tokenJob = null
        callJob?.cancel()
        callJob = null
        cancelFlush()
        updater = null
        unregisterMonitors()
        if (promoted) {
            promoted = false
            try {
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
        }
        if (stopService) stopServiceSelf()
    }

    private fun stopServiceSelf() {
        try {
            if (lastStartId >= 0) stopSelf(lastStartId) else stopSelf()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val EXTRA_TOKEN = "token"

        /**
         * Explicit visible-start request. Ordinary startService is used instead of
         * startForegroundService because a cancelled/obsolete token may stop before promotion;
         * the service promotes itself synchronously in onStartCommand.
         */
        internal fun start(context: Context, token: String): Boolean {
            if (token.isBlank()) return false
            val intent = Intent(context, CallService::class.java).putExtra(EXTRA_TOKEN, token)
            return try {
                context.startService(intent) != null
            } catch (_: Exception) {
                false
            }
        }
    }
}
