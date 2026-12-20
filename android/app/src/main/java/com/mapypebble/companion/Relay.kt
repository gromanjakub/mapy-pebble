package com.mapypebble.companion

import android.content.Context
import android.util.Log
import io.rebble.pebblekit2.client.DefaultPebbleSender
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import io.rebble.pebblekit2.common.model.TransmissionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

/** State shown on the watch. */
data class WatchState(
    val active: Boolean = false,
    val distance: String = "",
    val instruction: String = "",
    val info: String = "",
    val icon: IconData? = null,
) {
    fun sameAs(o: WatchState) = active == o.active && distance == o.distance &&
        instruction == o.instruction && info == o.info && icon?.hash == o.icon?.hash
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

    private fun ensureStarted(ctx: Context) = synchronized(lock) {
        if (appCtx == null) {
            appCtx = ctx.applicationContext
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
            if (launch) wantLaunch = true
        }
        trigger.trySend(Unit)
    }

    val current: WatchState get() = synchronized(lock) { wanted }

    /** The watchapp (re)started and asked for everything. */
    fun onWatchReady(ctx: Context, size: Int) {
        ensureStarted(ctx)
        synchronized(lock) {
            if (size in 16..96) iconSize = size
            sent = null; placesDirty = true; watchAppClosed = false
        }
        trigger.trySend(Unit)
    }

    fun onWatchAppClosed() = synchronized(lock) { watchAppClosed = true; sent = null }

    fun placesChanged(ctx: Context) {
        ensureStarted(ctx)
        synchronized(lock) { placesDirty = true }
        trigger.trySend(Unit)
    }

    private suspend fun flush() {
        val ctx = appCtx ?: return
        val s = sender ?: return
        val prefs = Prefs(ctx)
        repeat(3) { attempt ->
            val state: WatchState; val prev: WatchState?; val vibe: Int; val launch: Boolean; val places: Boolean
            synchronized(lock) {
                state = wanted; prev = sent; vibe = pendingVibe; launch = wantLaunch; places = placesDirty
                if (watchAppClosed && !launch) return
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

            val result = s.sendDataToPebble(APP_UUID, d)
            val outcomes = result?.values?.toList()
            lastResult = when {
                result == null -> "Pebble app not reachable"
                outcomes!!.isEmpty() -> "no watch connected"
                else -> outcomes.joinToString { it.toString() }
            }
            Log.d(TAG, "sent ${d.keys} -> $lastResult")
            when {
                outcomes != null && outcomes.any { it is TransmissionResult.Success } -> {
                    synchronized(lock) {
                        sent = state
                        if (pendingVibe == vibe) pendingVibe = 0
                        if (places) placesDirty = false
                        wantLaunch = false; watchAppClosed = false
                    }
                    // loop once more in case the state moved on while we were sending
                }
                outcomes != null && outcomes.any { it is TransmissionResult.FailedDifferentAppOpen } -> {
                    synchronized(lock) { sent = null; wantLaunch = false; watchAppClosed = !launch; pendingVibe = 0 }
                    if (!launch || attempt > 0) return
                    // Open the watchapp; it then sends Ready and gets the full state.
                    s.startAppOnTheWatch(APP_UUID)
                    delay(1500)
                }
                else -> {
                    synchronized(lock) { sent = null; pendingVibe = 0 }
                    return
                }
            }
        }
    }
}
