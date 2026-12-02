package com.scall.phone.telecom

import android.os.Build
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.OutcomeReceiver
import android.telecom.Call
import android.telecom.CallEndpoint
import android.telecom.CallEndpointException
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class EndCallProgress { IDLE, ENDING, STILL_ACTIVE }

/** A Telecom-disconnected or orphaned callback must not retain a ghost call. */
internal fun retainTelecomCallCallback(reportedByTelecom: Boolean, state: Int): Boolean =
    reportedByTelecom && state != Call.STATE_DISCONNECTED

/** Never use the system fallback when another call could be disconnected. */
internal fun canSafelyTryTelecomEndFallback(
    callState: Int,
    liveCallCount: Int,
    hasPermission: Boolean
): Boolean =
    hasPermission && liveCallCount == 1 &&
        callState in listOf(Call.STATE_ACTIVE, Call.STATE_DIALING, Call.STATE_CONNECTING)

internal data class CallSnapshot(
    val number: String,
    val displayName: String,
    val state: Int,
    val canHold: Boolean,
    val canAddCall: Boolean,
    val canMerge: Boolean,
    val canSwap: Boolean,
    val isMuted: Boolean,
    val speakerOn: Boolean,
    val bluetoothAvailable: Boolean,
    val connectedAtMillis: Long,
    val accountLabel: String?,
    val audioRouteLabel: String,
    val availableAudioRoutes: List<CallAudioRoute>,
    val audioRouteError: String?,
    val audioRouteKind: String = "other"
)

/**
 * Lightweight bridge between Android Telecom's live Call objects and Compose.
 * The call objects remain entirely under Android Telecom control.
 */
internal object CallBridge {
    private var service: InCallService? = null
    private var latestEndpoints: List<CallEndpoint> = emptyList()
    private var latestEndpoint: CallEndpoint? = null
    private var latestMute: Boolean? = null
    private var routeError: String? = null
    private val callbacks = linkedMapOf<Call, Call.Callback>()
    private val mutable = MutableStateFlow<CallSnapshot?>(null)
    val current = mutable.asStateFlow()
    private val endProgressMutable = MutableStateFlow(EndCallProgress.IDLE)
    val endProgress = endProgressMutable.asStateFlow()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var endingTarget: Call? = null
    private var endRequestSequence = 0
    private var endingSinceMillis = 0L
    private var callActionPendingUntil = 0L

    private fun safelyUnregister(call: Call, callback: Call.Callback) {
        try {
            call.unregisterCallback(callback)
        } catch (error: RuntimeException) {
            android.util.Log.w("SCallBridge", "Call callback already removed", error)
        }
    }

    private inline fun safeCallAction(name: String, action: () -> Unit) {
        try {
            action()
        } catch (error: RuntimeException) {
            android.util.Log.w("SCallBridge", "Telecom action failed: $name", error)
            refresh()
        }
    }

    fun bind(inCallService: InCallService) {
        if (service !== inCallService && service != null) {
            // A replacement Telecom binding must not inherit callbacks from
            // the older service. The old service's onDestroy can arrive later.
            callbacks.toMap().forEach { (call, callback) ->
                safelyUnregister(call, callback)
            }
            callbacks.clear()
            clearEnding()
        }
        service = inCallService
        latestEndpoints = emptyList()
        latestEndpoint = null
        latestMute = null
        routeError = null
        refreshFromTelecom()
    }

    fun unbind(inCallService: InCallService) {
        // An older binding's onDestroy MUST NOT erase the current call.
        if (!isCurrentTelecomBinding(service, inCallService)) return
        service = null
        latestEndpoints = emptyList()
        latestEndpoint = null
        latestMute = null
        routeError = null
        callbacks.toMap().forEach { (call, callback) ->
            safelyUnregister(call, callback)
        }
        callbacks.clear()
        clearEnding()
        callActionPendingUntil = 0L
        mutable.value = null
    }

    /**
     * Recover live Android Telecom calls after activity/service recreation.
     * Never invent a call: when Telecom reports none, show the user an honest
     * reconnect state instead of a fake connected-call screen.
     */
    fun refreshFromTelecom() {
        // Only Telecom's actual live-call list is authoritative. A stale Call
        // callback can survive an OEM's missing onCallRemoved() event and keep
        // the ended-call screen visible indefinitely.
        val telecomCalls: List<Call>? = try {
            service?.calls?.toList()
        } catch (error: RuntimeException) {
            android.util.Log.w("SCallBridge", "Unable to refresh Telecom calls", error)
            null
        }
        // A null service or failed query is NOT evidence that a call ended.
        if (telecomCalls != null) {
            // Reconcile callback registry against Telecom. Never mistake a
            // previous call's stale callback for a new/connected call.
            val stale = callbacks.keys.filter {
                !retainTelecomCallCallback(it in telecomCalls, it.state)
            }
            stale.forEach { oldCall ->
                callbacks.remove(oldCall)?.let { safelyUnregister(oldCall, it) }
                if (endingTarget === oldCall) clearEnding()
            }
            telecomCalls.forEach { call ->
                try {
                    if (call.state != Call.STATE_DISCONNECTED && !callbacks.containsKey(call)) {
                        addCall(call)
                    }
                } catch (error: RuntimeException) {
                    android.util.Log.w("SCallBridge", "Unable to register live Telecom call", error)
                }
            }
        }
        refresh()
    }


    fun addCall(call: Call) {
        val callback = object : Call.Callback() {
            override fun onStateChanged(call: Call, state: Int) {
                if (call === endingTarget &&
                    (state == Call.STATE_DISCONNECTING || state == Call.STATE_DISCONNECTED)) {
                    clearEnding()
                }
                refresh()
            }
            override fun onDetailsChanged(call: Call, details: Call.Details) = refresh()
            override fun onCallDestroyed(call: Call) = removeCall(call)
            override fun onChildrenChanged(call: Call, children: MutableList<Call>) = refresh()
            override fun onConferenceableCallsChanged(call: Call, conferenceableCalls: MutableList<Call>) = refresh()
            override fun onParentChanged(call: Call, parent: Call?) = refresh()
        }
        if (!callbacks.containsKey(call)) {
            try {
                call.registerCallback(callback)
                callbacks[call] = callback
            } catch (error: RuntimeException) {
                android.util.Log.w("SCallBridge", "Unable to observe Telecom call", error)
            }
        }
        refresh()
    }

    fun removeCall(call: Call) {
        callbacks.remove(call)?.let { callback -> safelyUnregister(call, callback) }
        if (call === endingTarget) clearEnding()
        refresh()
    }

    private fun primaryCall(): Call? {
        val available = callbacks.keys.filter {
            it.state != Call.STATE_DISCONNECTED && it.state != Call.STATE_DISCONNECTING
        }
        return available.firstOrNull { it.state == Call.STATE_RINGING }
            ?: available.firstOrNull { it.state == Call.STATE_ACTIVE }
            ?: available.firstOrNull()
    }

    fun refresh() {
        try {
            refreshSnapshot()
        } catch (error: RuntimeException) {
            // Vendor Telecom implementations can report an incomplete call while binding.
            // Never terminate the phone process because a snapshot is not ready yet.
            android.util.Log.e("SCallBridge", "Unable to read Telecom call snapshot", error)
            // A temporarily unreadable OEM call snapshot must not blank a live call UI.
            if (callbacks.isEmpty()) mutable.value = null
        }
    }

    private fun refreshSnapshot() {
        val call = primaryCall()
        if (call == null) {
            mutable.value = null
            return
        }
        val details = call.details
        val liveCalls = callbacks.keys.filter { it.state != Call.STATE_DISCONNECTED && it.state != Call.STATE_DISCONNECTING }
        val canSwapCalls = liveCalls.any { it.state == Call.STATE_ACTIVE } &&
            liveCalls.any { it.state == Call.STATE_HOLDING } ||
            (call.parent == null && details.can(Call.Details.CAPABILITY_SWAP_CONFERENCE))
        val canMergeCalls = liveCalls.any { candidate ->
            candidate.conferenceableCalls.any { it in liveCalls } ||
                candidate.details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE)
        }
        @Suppress("DEPRECATION")
        val audio = try { service?.callAudioState } catch (_: Exception) { null }
        val modern = Build.VERSION.SDK_INT >= 34
        val endpoint = if (modern) latestEndpoint ?: try { service?.currentCallEndpoint }
            catch (_: Exception) { null }
            else null
        val routes = if (modern) {
            latestEndpoints.map { option ->
                CallAudioRoute(
                    key = "modern:${option.identifier}",
                    title = option.endpointName.toString().ifBlank { "Audio device" },
                    kind = when (option.endpointType) {
                        CallEndpoint.TYPE_EARPIECE -> "earpiece"
                        CallEndpoint.TYPE_WIRED_HEADSET -> "wired"
                        CallEndpoint.TYPE_BLUETOOTH -> "bluetooth"
                        CallEndpoint.TYPE_SPEAKER -> "speaker"
                        CallEndpoint.TYPE_STREAMING -> "streaming"
                        else -> "other"
                    }
                )
            }
        } else legacyAudioRoutes(audio?.supportedRouteMask ?: 0)
        val activeKind = if (modern) when (endpoint?.endpointType) {
            CallEndpoint.TYPE_EARPIECE -> "earpiece"
            CallEndpoint.TYPE_WIRED_HEADSET -> "wired"
            CallEndpoint.TYPE_BLUETOOTH -> "bluetooth"
            CallEndpoint.TYPE_SPEAKER -> "speaker"
            CallEndpoint.TYPE_STREAMING -> "streaming"
            else -> "other"
        } else when (audio?.route) {
            CallAudioState.ROUTE_EARPIECE -> "earpiece"
            CallAudioState.ROUTE_WIRED_HEADSET -> "wired"
            CallAudioState.ROUTE_BLUETOOTH -> "bluetooth"
            CallAudioState.ROUTE_SPEAKER -> "speaker"
            else -> "other"
        }
        val routeLabel = if (modern) endpoint?.endpointName?.toString()?.takeIf { it.isNotBlank() }
            ?: routeKindLabel(activeKind)
            else routeKindLabel(activeKind)
        val earlier = mutable.value
        val connecting = call.state == Call.STATE_ACTIVE
        val accountLabel = try {
            val manager = service?.getSystemService(android.content.Context.TELECOM_SERVICE)
                as? android.telecom.TelecomManager
            details.accountHandle?.let { manager?.getPhoneAccount(it)?.label?.toString() }
        } catch (_: Exception) { null }
        mutable.value = CallSnapshot(
            number = details.handle?.schemeSpecificPart.orEmpty(),
            displayName = details.callerDisplayName?.toString().orEmpty(),
            state = call.state,
            canHold = details.can(Call.Details.CAPABILITY_HOLD),
            canAddCall = service?.canAddCall() == true,
            canMerge = canMergeCalls,
            canSwap = canSwapCalls,
            isMuted = if (modern) latestMute ?: audio?.isMuted ?: false
                else audio?.isMuted ?: false,
            speakerOn = activeKind == "speaker",
            bluetoothAvailable = routes.any { it.kind == "bluetooth" },
            connectedAtMillis = if (connecting) {
                details.connectTimeMillis.takeIf { it > 0 }
                    ?: earlier?.connectedAtMillis?.takeIf { it > 0 }
                    ?: System.currentTimeMillis()
            } else 0L,
            accountLabel = accountLabel,
            audioRouteLabel = routeLabel,
            availableAudioRoutes = routes,
            audioRouteError = routeError,
            audioRouteKind = activeKind
        )
    }

    fun answer() = safeCallAction("answer") {
        primaryCall()?.takeIf { it.state == Call.STATE_RINGING }
            ?.answer(VideoProfile.STATE_AUDIO_ONLY)
    }

    fun reject() = safeCallAction("reject") {
        primaryCall()?.takeIf { it.state == Call.STATE_RINGING }?.reject(false, null)
    }

    /**
     * End the requested call immediately. Retry only while Android Telecom
     * reports the exact same Call as live. Never end a later replacement call.
     */
    fun disconnect() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { disconnect() }
            return
        }
        val liveCalls = (runCatching { service?.calls?.toList().orEmpty() }
            .getOrDefault(emptyList()) + callbacks.keys)
            .distinct()
            .filter { it.state != Call.STATE_DISCONNECTED && it.state != Call.STATE_DISCONNECTING }
        val call = liveCalls.minByOrNull { endCallPriority(it.state) }
        if (call == null) {
            refreshFromTelecom()
            return
        }

        val now = SystemClock.elapsedRealtime()
        // Only ignore accidental double taps, rather than locking for seconds.
        if (endingTarget === call && now - endingSinceMillis < 400L) return
        endingTarget = call
        endingSinceMillis = now
        endProgressMutable.value = EndCallProgress.ENDING
        val requestId = ++endRequestSequence

        fun stillSameLiveCall(): Boolean {
            if (requestId != endRequestSequence || endingTarget !== call) return false
            if (call.state == Call.STATE_DISCONNECTED || call.state == Call.STATE_DISCONNECTING) {
                clearEnding()
                return false
            }
            val present = runCatching { service?.calls?.contains(call) == true }
                .getOrDefault(false) || callbacks.containsKey(call)
            if (!present) clearEnding()
            return present
        }

        fun sendEndRequest() {
            if (!stillSameLiveCall()) return
            try {
                call.disconnect()
            } catch (error: RuntimeException) {
                android.util.Log.w("SCallBridge", "End-call request failed", error)
                endProgressMutable.value = EndCallProgress.STILL_ACTIVE
            }
        }

        sendEndRequest()
        mainHandler.postDelayed({
            if (stillSameLiveCall()) {
                sendEndRequest()
                refresh()
            }
        }, 450L)
        mainHandler.postDelayed({
            if (stillSameLiveCall()) {
                sendEndRequest()
                refresh()
            }
        }, 1200L)
        mainHandler.postDelayed({
            if (!stillSameLiveCall()) return@postDelayed
            // Some vendor dialer stacks ignore Call.disconnect() from an
            // InCallService but honor TelecomManager.endCall(). This API is
            // deprecated but supported on Android 9+, and used *only* as a
            // permission-checked fallback for a SINGLE ongoing non-ringing
            // phone call, so a second or incoming call cannot be ended.
            val owner = service
            if (owner != null && Build.VERSION.SDK_INT >= 28) {
                val allCalls = runCatching { owner.calls.toList() }.getOrNull()
                val count = allCalls?.count {
                    it.state != Call.STATE_DISCONNECTED &&
                        it.state != Call.STATE_DISCONNECTING
                } ?: 0
                val permissionGranted =
                    owner.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) ==
                        PackageManager.PERMISSION_GRANTED
                if (canSafelyTryTelecomEndFallback(call.state, count, permissionGranted)) {
                    try {
                        val manager = owner.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                        @Suppress("DEPRECATION")
                        val accepted = manager?.endCall() == true
                        if (!accepted) {
                            android.util.Log.w("SCallBridge", "Telecom fallback did not accept end request")
                        }
                    } catch (error: RuntimeException) {
                        android.util.Log.w("SCallBridge", "Telecom fallback unavailable", error)
                    }
                }
            }
        }, 1650L)
        mainHandler.postDelayed({
            if (stillSameLiveCall()) {
                endProgressMutable.value = EndCallProgress.STILL_ACTIVE
                refresh()
            }
        }, 2700L)
    }

    private fun clearEnding() {
        endRequestSequence++
        endingTarget = null
        endProgressMutable.value = EndCallProgress.IDLE
    }

    /**
     * Telecom owns state transitions. A short command guard prevents accidental
     * repeated taps without pretending the network has already completed a request.
     */
    private inline fun guardedCallAction(name: String, action: () -> Unit) {
        val now = SystemClock.elapsedRealtime()
        if (now < callActionPendingUntil) return
        callActionPendingUntil = now + 600L
        safeCallAction(name, action)
    }

    fun holdOrUnhold() = guardedCallAction("hold/resume") {
        val available = callbacks.keys.filter { it.state != Call.STATE_DISCONNECTED }
        val call = available.firstOrNull { it.state == Call.STATE_ACTIVE }
            ?: available.firstOrNull { it.state == Call.STATE_HOLDING }
            ?: return@guardedCallAction
        when (call.state) {
            Call.STATE_ACTIVE -> if (call.details.can(Call.Details.CAPABILITY_HOLD)) call.hold()
            Call.STATE_HOLDING -> call.unhold()
        }
    }

    fun swap() = guardedCallAction("swap") {
        val available = callbacks.keys.filter { it.state != Call.STATE_DISCONNECTED }
        val active = available.firstOrNull { it.state == Call.STATE_ACTIVE }
        val held = available.firstOrNull { it.state == Call.STATE_HOLDING }
        if (active != null && held != null) {
            // Unholding the other call asks Telecom to hold the active call.
            held.unhold()
        } else {
            val conference = available.firstOrNull {
                it.parent == null && it.details.can(Call.Details.CAPABILITY_SWAP_CONFERENCE)
            } ?: return@guardedCallAction
            conference.swapConference()
        }
    }

    fun merge() = guardedCallAction("merge") {
        val available = callbacks.keys.filter { it.state != Call.STATE_DISCONNECTED }
        val pair = available.firstNotNullOfOrNull { call ->
            call.conferenceableCalls.firstOrNull { it in available && it !== call }
                ?.let { other -> call to other }
        }
        if (pair != null) {
            pair.first.conference(pair.second)
        } else {
            val conference = available.firstOrNull {
                it.details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE)
            } ?: return@guardedCallAction
            conference.mergeConference()
        }
    }

    fun addCall() = safeCallAction("add call") {
        service?.startActivity(android.content.Intent(android.content.Intent.ACTION_DIAL).apply {
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    fun toggleMute() {
        val state = mutable.value ?: return
        try {
            service?.setMuted(!state.isMuted)
        } catch (_: Exception) {
            routeError = "Unable to change microphone mute; try again"
            refresh()
        }
    }

    /**
     * Use Android Telecom rather than AudioManager: the OS owns the cellular
     * microphone, audio focus, Bluetooth profile and speaker routing.
     */
    fun changeAudioRoute(key: String) {
        val owner = service ?: return
        val state = mutable.value ?: return
        if (state.availableAudioRoutes.none { it.key == key }) {
            routeError = "This audio device disconnected. Choose another."
            refresh()
            return
        }
        routeError = null
        if (Build.VERSION.SDK_INT >= 34) {
            val endpoint = latestEndpoints.firstOrNull {
                key == "modern:${it.identifier}"
            }
            if (endpoint == null) {
                routeError = "Audio route not ready. Try again."
                refresh()
                return
            }
            try {
                owner.requestCallEndpointChange(
                    endpoint, owner.mainExecutor,
                    object : OutcomeReceiver<Void, CallEndpointException> {
                        override fun onResult(result: Void?) {
                            routeError = null
                            refresh()
                        }
                        override fun onError(error: CallEndpointException) {
                            routeError = "Audio route switch failed. Try another output."
                            refresh()
                        }
                    }
                )
            } catch (_: Exception) {
                routeError = "Unable to switch audio. Try another output."
            }
        } else {
            val choice = state.availableAudioRoutes.firstOrNull { it.key == key }
            val route = when (choice?.kind) {
                "earpiece" -> CallAudioState.ROUTE_EARPIECE
                "wired" -> CallAudioState.ROUTE_WIRED_HEADSET
                "bluetooth" -> CallAudioState.ROUTE_BLUETOOTH
                "speaker" -> CallAudioState.ROUTE_SPEAKER
                else -> null
            }
            if (route != null) {
                try {
                    @Suppress("DEPRECATION")
                    owner.setAudioRoute(route)
                } catch (_: Exception) {
                    routeError = "Unable to switch audio. Try another output."
                }
            }
        }
        refresh()
    }

    fun toggleSpeaker() {
        val state = mutable.value ?: return
        val destination = if (state.speakerOn) nonSpeakerFallback(state.availableAudioRoutes)
            else state.availableAudioRoutes.firstOrNull { it.kind == "speaker" }
        if (destination != null) changeAudioRoute(destination.key)
        else {
            routeError = "No supported audio output is available"
            refresh()
        }
    }

    fun selectBluetooth() {
        val destination = mutable.value?.availableAudioRoutes
            ?.firstOrNull { it.kind == "bluetooth" }
        if (destination != null) changeAudioRoute(destination.key)
        else {
            routeError = "Connect a Bluetooth headset to use Bluetooth audio"
            refresh()
        }
    }

    fun clearAudioRouteError() {
        routeError = null
        refresh()
    }

    fun updateAvailableEndpoints(endpoints: List<CallEndpoint>) {
        latestEndpoints = endpoints.toList()
        routeError = null
        refresh()
    }

    fun updateSelectedEndpoint(endpoint: CallEndpoint) {
        latestEndpoint = endpoint
        routeError = null
        refresh()
    }

    fun updateMutedState(muted: Boolean) {
        latestMute = muted
        refresh()
    }

    fun dtmf(digit: Char) = safeCallAction("DTMF") {
        primaryCall()?.let { call ->
            call.playDtmfTone(digit)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try {
                    call.stopDtmfTone()
                } catch (error: RuntimeException) {
                    android.util.Log.w("SCallBridge", "Call ended during DTMF tone", error)
                }
            }, 130)
        }
    }
}
