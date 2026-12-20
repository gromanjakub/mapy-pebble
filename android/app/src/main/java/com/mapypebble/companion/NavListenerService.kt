package com.mapypebble.companion

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/** Reads the navigation (and activity tracker) notification of Mapy.com and feeds [Relay]. */
class NavListenerService : NotificationListenerService() {
    private var activeKey: String? = null          // navigation notification
    private var navState: WatchState? = null
    private var stopAction: Notification.Action? = null
    private var trackerKey: String? = null         // activity tracker notification
    private var trackerState: WatchState? = null
    private var lastManeuver: String? = null
    private var lastMeters: Int? = null

    override fun onListenerConnected() { instance = this; rescan() }
    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        // The system can drop the binding (e.g. after an app update); ask for it back.
        try { requestRebind(ComponentName(this, NavListenerService::class.java)) } catch (e: Exception) {}
    }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    override fun onNotificationPosted(sbn: StatusBarNotification) { handle(sbn) }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.key == activeKey) endNavigation()
        if (sbn.key == trackerKey) { trackerKey = null; trackerState = null; publish() }
    }

    val isNavigating: Boolean get() = activeKey != null

    /** Re-reads the current notifications, e.g. when the watchapp starts. */
    fun rescan() {
        val prefs = Prefs(this)
        val pkgs = prefs.packageSet
        // If the list cannot be read, keep what we have rather than ending the navigation.
        val list = try { activeNotifications?.filter { it.packageName in pkgs } } catch (e: Exception) { null } ?: return
        activeKey?.let { k -> if (list.none { it.key == k }) endNavigation() }
        trackerKey?.let { k -> if (list.none { it.key == k }) { trackerKey = null; trackerState = null } }
        list.forEach { handle(it, forceSend = true) }
        // Nothing to show: make sure the watch is not left on an old instruction
        // (e.g. this process was restarted, or the removal was missed while unbound).
        if (activeKey == null && !testMode) publish()
    }

    /** Presses the notification's own "end navigation" button. False when there is none. */
    fun stopNavigation(): Boolean {
        val action = stopAction ?: return false
        return try { action.actionIntent.send(); true } catch (e: Exception) { Log.w(TAG, "stop failed", e); false }
    }

    private fun endNavigation() {
        activeKey = null; navState = null; stopAction = null; lastManeuver = null; lastMeters = null
        if (!testMode) publish()
    }

    /** Navigation wins over the tracker; with neither the watch goes idle. */
    private fun publish(vibe: Int = 0, launch: Boolean = false) {
        val state = navState ?: trackerState ?: WatchState(active = false)
        if (!state.sameAs(Relay.current) || vibe != 0)
            Log.d(TAG, "show: '${state.distance}' | '${state.instruction}' | '${state.info}' eta=${state.eta} " +
                "progress=${state.progress} icon=${state.icon?.hash}" + (if (vibe != 0) " vibe=$vibe" else ""))
        Relay.update(this, state, vibe, launch)
    }

    private fun handle(sbn: StatusBarNotification, forceSend: Boolean = false) {
        // Foreign notifications can hold anything; a crash here would take the listener
        // down, and it would crash again on the same notification after the restart.
        try { handleUnsafe(sbn, forceSend) } catch (t: Throwable) { Log.w(TAG, "cannot read ${sbn.key}", t) }
    }

    private fun handleUnsafe(sbn: StatusBarNotification, forceSend: Boolean) {
        val prefs = Prefs(this)
        if (sbn.packageName !in prefs.packageSet) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val cap = NotificationReader.read(this, sbn)
        recent.addFirst(cap); while (recent.size > 8) recent.removeLast()
        val texts = cap.texts.map { it.text }

        if (Parsing.isTracker(sbn.packageName, cap.ongoing, cap.channel)) {
            val f = Parsing.extractTracker(texts)
            trackerKey = sbn.key
            trackerState = WatchState(true, f.distance, f.instruction, f.info)
            lastTrackerCapture = cap
            if (navState == null) { testMode = false; publish() }
            return
        }

        val fields = Parsing.extractFields(texts)
        val isNav = Parsing.isNavigation(sbn.packageName, cap.ongoing, cap.category, cap.channel, fields.distance.isNotEmpty())
        if (isNav || sbn.key == activeKey) lastNavCapture = cap
        if (!isNav && sbn.key != activeKey) return

        val starting = activeKey == null
        activeKey = sbn.key
        if (starting) WatchListenerService.cancelStartPrompt(this)  // navigation did start
        // The button that ends the navigation ("Ukončit"); with a single action it must be that one.
        val actions = n.actions?.toList().orEmpty()
        stopAction = actions.firstOrNull { a -> STOP_WORDS.any { a.title?.toString()?.contains(it, true) == true } }
            ?: actions.singleOrNull()

        val icon = NotificationReader.pickIcon(cap, prefs.iconSource)
            ?.let { NotificationReader.toIconData(it, Relay.iconSize, prefs.invertIcon) }
        navState = WatchState(true, fields.distance, fields.instruction, fields.info, icon, fields.eta, cap.progress)
        lastFields = fields

        var vibe = 0
        val maneuver = "${icon?.hash}|${fields.instruction}"
        val meters = Parsing.parseMeters(fields.distance)
        if (fields.rerouting) {
            // Recalculating: nothing to announce. The remembered maneuver is kept, so coming
            // back to the same instruction afterwards does not buzz again.
        } else {
            if (!forceSend) {
                if (prefs.vibeManeuver && maneuver != lastManeuver) vibe = 1
                val limit = prefs.approachMeters
                val before = lastMeters
                if (limit > 0 && meters != null && before != null && meters < limit && before >= limit) vibe = 2
            }
            lastManeuver = maneuver; lastMeters = meters
        }
        testMode = false
        publish(vibe, launch = starting && prefs.autoLaunch)
    }

    companion object {
        private const val TAG = "MapyPebble"
        private val STOP_WORDS = listOf("ukončit", "ukončiť", "stop", "end", "exit", "beenden", "zakończ")
        @Volatile var instance: NavListenerService? = null
        @Volatile var lastNavCapture: Capture? = null
        @Volatile var lastTrackerCapture: Capture? = null
        @Volatile var lastFields: NavFields? = null
        /** True while the demo instruction from the settings screen is shown. */
        @Volatile var testMode = false
        val recent = java.util.concurrent.ConcurrentLinkedDeque<Capture>()

        fun hasAccess(ctx: Context): Boolean {
            val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
            val me = ComponentName(ctx, NavListenerService::class.java)
            return flat.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}
