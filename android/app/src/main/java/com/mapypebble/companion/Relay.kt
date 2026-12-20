package com.mapypebble.companion

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.rebble.pebblekit2.client.DefaultPebbleSender
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import io.rebble.pebblekit2.common.model.TransmissionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** State shown on the watch. */
data class WatchState(
    val active: Boolean = false,
    val distance: String = "",
    val instruction: String = "",
    val info: String = "",
    val icon: IconData? = null,
    val eta: String = "",
    val progress: Int = -1,
) {
    fun sameAs(o: WatchState) = active == o.active && distance == o.distance &&
        instruction == o.instruction && info == o.info && icon?.hash == o.icon?.hash &&
        eta == o.eta && progress == o.progress
}

/** Keeps the watch in sync with the latest [WatchState]; sends only what changed. */
object Relay {
    private const val TAG = "MapyPebble"
    val APP_UUID: UUID = UUID.fromString("e30c1490-8865-4ba0-b4d8-31f9a8cec82f")

    // AppMessage keys: 10000 + index in the watchapp's package.json "messageKeys"
    private const val K_NAV_STATE = 10000u
    private const val K_DISTANCE = 10001u
    private const val K_INSTRUCTION = 10002u
    private const val K_INFO = 10003u
    private const val K_ICON_W = 10004u
    private const val K_ICON_H = 10005u
    private const val K_ICON_DATA = 10006u
    private const val K_VIBE = 10007u
    const val K_READY = 10008u
    const val K_ICON_SIZE = 10009u
    private const val K_PLACES = 10010u
    const val K_NAVIGATE_TO = 10011u
    private const val K_PROGRESS = 10012u
    private const val K_ETA = 10013u
    const val K_COMMAND = 10014u
    const val K_MAP_REQUEST = 10015u
    const val K_MAP_W = 10016u
    const val K_MAP_H = 10017u
    const val K_MAP_ZOOM = 10018u
    const val K_MAP_OFFSET = 10019u
    const val K_MAP_DATA = 10020u
    const val K_MAP_ERROR = 10021u
    const val COMMAND_STOP_NAVIGATION = 1

    @Volatile var iconSize = 96
        private set
    @Volatile var lastResult = "nothing sent yet"
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val trigger = Channel<Unit>(Channel.CONFLATED)
    private val lock = Any()
    private var sender: DefaultPebbleSender? = null
    private var appCtx: Context? = null

    private var wanted = WatchState()
    private var sent: WatchState? = null       // null = watch state unknown, send everything
    private var placesDirty = true
    private var pendingVibe = 0
    private var wantLaunch = false
    private var watchAppClosed = false         // stop sending until the watchapp says hello again

    // Back-off after the watch or the Pebble app could not be reached.
    private const val MAX_RETRIES = 8
    private var failures = 0
    private var nextAttemptAt = 0L             // SystemClock.elapsedRealtime()
    private var retryJob: Job? = null
    private var unreachable = 0                // consecutive sends that never reached the Pebble app
    /** Bumped whenever the watchapp (re)starts or closes: results of older sends say nothing about it. */
    private var generation = 0
    private const val SEND_TIMEOUT_MS = 15_000L
    /** One message at a time: map chunks and state updates share the link. */
    private val sendLock = Mutex()
    private var launchedByUs = false           // we opened the watchapp for this navigation
    private var closeJob: Job? = null

    private fun ensureStarted(ctx: Context) = synchronized(lock) {
        if (appCtx == null) {
            appCtx = ctx.applicationContext
            iconSize = Prefs(ctx).iconSize
            sender = DefaultPebbleSender(ctx.applicationContext)
            scope.launch { for (u in trigger) runCatching { flush() }.onFailure { Log.w(TAG, "send failed", it) } }
        }
    }

    /** New navigation state; [vibe] 0 none, 1 short, 2 double. [launch] opens the watchapp if needed. */
    fun update(ctx: Context, state: WatchState, vibe: Int = 0, launch: Boolean = false) {
        ensureStarted(ctx)
        synchronized(lock) {
            wanted = state
            if (vibe > pendingVibe) pendingVibe = vibe
            // never open the watchapp for a navigation that has already ended
            wantLaunch = state.active && (launch || wantLaunch)
        }
        trigger.trySend(Unit)
    }

    val current: WatchState get() = synchronized(lock) { wanted }

    /** The watchapp (re)started and asked for everything. */
    fun onWatchReady(ctx: Context, size: Int) {
        ensureStarted(ctx)
        synchronized(lock) {
            if (size in 16..96 && size != iconSize) { iconSize = size; Prefs(ctx).iconSize = size }
            generation++
            sent = null; placesDirty = true; watchAppClosed = false
            pendingVibe = 0                    // queued while the app was closed: stale by now
            failures = 0; nextAttemptAt = 0    // the watch is demonstrably reachable
        }
        trigger.trySend(Unit)
    }

    fun onWatchAppClosed() = synchronized(lock) { generation++; watchAppClosed = true; sent = null; launchedByUs = false }

    fun placesChanged(ctx: Context) {
        ensureStarted(ctx)
        synchronized(lock) { placesDirty = true }
        trigger.trySend(Unit)
    }

    /** Sends one message outside the state machine (map chunks, errors). True when a watch took it. */
    suspend fun sendDirect(ctx: Context, d: Map<UInt, PebbleDictionaryItem>): Boolean {
        ensureStarted(ctx)
        val s = synchronized(lock) { sender } ?: return false
        return try {
            sendLock.withLock { withTimeout(SEND_TIMEOUT_MS) { s.sendDataToPebble(APP_UUID, d) } }
                ?.values?.any { it is TransmissionResult.Success } == true
        } catch (e: TimeoutCancellationException) { false }
    }

    /** Wakes [flush] up after [waitMs]; call with [lock] held. */
    private fun scheduleRetry(waitMs: Long) {
        retryJob?.cancel()
        retryJob = scope.launch { delay(waitMs + 20); trigger.trySend(Unit) }
    }

    private suspend fun flush() {
        val ctx = appCtx ?: return
        var s = sender ?: return
        val prefs = Prefs(ctx)
        repeat(3) { attempt ->
            val state: WatchState; val prev: WatchState?; val vibe: Int; val launch: Boolean; val places: Boolean
            val gen: Int
            synchronized(lock) {
                state = wanted; prev = sent; vibe = pendingVibe; launch = wantLaunch; places = placesDirty
                gen = generation
                if (watchAppClosed && !launch) { pendingVibe = 0; return }
                val wait = nextAttemptAt - SystemClock.elapsedRealtime()
                if (wait > 0) { scheduleRetry(wait); return }
            }
            if (prev != null && prev.sameAs(state) && vibe == 0 && !places) return

            fun fix(t: String, max: Int) =
                Parsing.truncateUtf8(if (prefs.stripDiacritics) Parsing.stripDiacritics(t) else t, max)

            val d = HashMap<UInt, PebbleDictionaryItem>()
            if (prev == null || prev.active != state.active) d[K_NAV_STATE] = PebbleDictionaryItem.Int32(if (state.active) 1 else 0)
            if (state.active) {
                // NavState=0 clears the watch, so after a state change every field is resent.
                val all = prev == null || !prev.active
                if (all || prev!!.distance != state.distance) d[K_DISTANCE] = PebbleDictionaryItem.Text(fix(state.distance, 23))
                if (all || prev!!.instruction != state.instruction) d[K_INSTRUCTION] = PebbleDictionaryItem.Text(fix(state.instruction, 95))
                if (all || prev!!.info != state.info) d[K_INFO] = PebbleDictionaryItem.Text(fix(state.info, 47))
                if (all || prev!!.eta != state.eta) d[K_ETA] = PebbleDictionaryItem.Text(fix(state.eta, 11))
                if (all || prev!!.progress != state.progress) d[K_PROGRESS] = PebbleDictionaryItem.Int32(state.progress)
                if (all || prev!!.icon?.hash != state.icon?.hash) {
                    d[K_ICON_W] = PebbleDictionaryItem.Int32(state.icon?.w ?: 0)
                    d[K_ICON_H] = PebbleDictionaryItem.Int32(state.icon?.h ?: 0)
                    state.icon?.let { d[K_ICON_DATA] = PebbleDictionaryItem.Bytes(it.bytes) }
                }
            }
            if (places) d[K_PLACES] = PebbleDictionaryItem.Text(
                fix(prefs.places.take(Prefs.MAX_PLACES).joinToString("\n") { it.name.replace('\n', ' ') }, 399))
            if (vibe != 0) d[K_VIBE] = PebbleDictionaryItem.Int32(vibe)
            if (d.isEmpty()) return

            // The library has no timeout of its own and only expects a dead binder, so a hung or
            // misbehaving Pebble app must not be able to stall or kill this loop.
            var problem: String? = null
            val result = try {
                sendLock.withLock { withTimeout(SEND_TIMEOUT_MS) { s.sendDataToPebble(APP_UUID, d) } }
            } catch (e: TimeoutCancellationException) {
                problem = "Pebble app did not answer"; null
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                problem = "send failed: ${t.javaClass.simpleName}"; null
            }
            val outcomes = result?.values?.toList()
            lastResult = when {
                problem != null -> problem
                result == null -> "Pebble app not reachable"
                outcomes!!.isEmpty() -> "no watch connected"
                else -> outcomes.joinToString { it.toString() }
            }
            if (result != null) unreachable = 0
            else if (++unreachable >= 3) {
                // A binding that failed once stays stuck inside the library; start over.
                unreachable = 0
                runCatching { s.close() }
                s = DefaultPebbleSender(ctx)
                synchronized(lock) { sender = s }
            }
            Log.d(TAG, "sent ${d.keys} -> $lastResult")
            when {
                outcomes != null && outcomes.any { it is TransmissionResult.Success } -> {
                    synchronized(lock) {
                        // If the watchapp restarted meanwhile, this ack may be for a partial update
                        // to a blank instance: leave the state unknown so everything is resent.
                        sent = if (gen == generation) state else null
                        if (pendingVibe == vibe) pendingVibe = 0
                        if (places) placesDirty = false
                        wantLaunch = false; watchAppClosed = false
                        failures = 0; nextAttemptAt = 0
                        // Navigation over and we were the ones who opened the watchapp:
                        // leave the "no navigation" screen up briefly, then go back to the watchface.
                        closeJob?.cancel()
                        if (!state.active && launchedByUs) {
                            launchedByUs = false
                            if (prefs.autoClose) closeJob = scope.launch {
                                delay(6000)
                                if (!current.active) withTimeoutOrNull(SEND_TIMEOUT_MS) {
                                    runCatching { s.stopAppOnTheWatch(APP_UUID) }
                                }
                            }
                        }
                    }
                    // loop once more in case the state moved on while we were sending
                }
                outcomes != null && outcomes.any { it is TransmissionResult.FailedDifferentAppOpen } -> {
                    synchronized(lock) {
                        sent = null; wantLaunch = false; pendingVibe = 0
                        if (gen == generation) watchAppClosed = !launch   // else it has just said hello
                        failures = 0; nextAttemptAt = 0
                    }
                    if (!launch || attempt > 0) return
                    // Open the watchapp; it then sends Ready and gets the full state.
                    synchronized(lock) { launchedByUs = true }
                    val starter = s
                    withTimeoutOrNull(SEND_TIMEOUT_MS) { runCatching { starter.startAppOnTheWatch(APP_UUID) } }
                    delay(1500)
                }
                else -> {
                    // Watch out of range, Pebble app not running, timeout... Retry with a growing
                    // pause so a final state (e.g. "navigation ended") still gets through after a
                    // short dropout; a vibration would be late by then, so it is dropped.
                    synchronized(lock) {
                        sent = null; pendingVibe = 0
                        failures++
                        val wait = minOf(30_000L, 1000L shl minOf(failures, 5))
                        nextAttemptAt = SystemClock.elapsedRealtime() + wait
                        if (failures <= MAX_RETRIES) scheduleRetry(wait)
                    }
                    return
                }
            }
        }
    }
}
