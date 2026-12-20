package com.mapypebble.companion

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** Reads the navigation notification of Mapy.com and feeds [Relay]. */
class NavListenerService : NotificationListenerService() {
    private var activeKey: String? = null
    private var lastManeuver: String? = null
    private var lastMeters: Int? = null

    override fun onListenerConnected() { instance = this; rescan() }
    override fun onListenerDisconnected() { if (instance === this) instance = null }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    override fun onNotificationPosted(sbn: StatusBarNotification) { handle(sbn) }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.key == activeKey) endNavigation()
    }

    /** Re-reads the current notifications, e.g. when the watchapp starts. */
    fun rescan() {
        val prefs = Prefs(this)
        val pkgs = prefs.packageSet
        val list = try { activeNotifications?.filter { it.packageName in pkgs } ?: emptyList() } catch (e: Exception) { emptyList() }
        activeKey?.let { k -> if (list.none { it.key == k }) endNavigation() }
        list.forEach { handle(it, forceSend = true) }
    }

    private fun endNavigation() {
        activeKey = null; lastManeuver = null; lastMeters = null
        if (!testMode) Relay.update(this, WatchState(active = false))
    }

    private fun handle(sbn: StatusBarNotification, forceSend: Boolean = false) {
        val prefs = Prefs(this)
        if (sbn.packageName !in prefs.packageSet) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val cap = NotificationReader.read(this, sbn)
        val fields = Parsing.extractFields(cap.texts.map { it.text })
        val isNav = cap.ongoing && (fields.distance.isNotEmpty() || cap.category == Notification.CATEGORY_NAVIGATION)
        recent.addFirst(cap); while (recent.size > 8) recent.removeLast()
        if (isNav || sbn.key == activeKey) lastNavCapture = cap
        if (!isNav && sbn.key != activeKey) return

        val starting = activeKey == null
        activeKey = sbn.key
        val icon = NotificationReader.pickIcon(cap, prefs.iconSource)
            ?.let { NotificationReader.toIconData(it, Relay.iconSize, prefs.invertIcon) }
        val state = WatchState(true, fields.distance, fields.instruction, fields.info, icon)
        lastFields = fields

        var vibe = 0
        val maneuver = "${icon?.hash}|${fields.instruction}"
        val meters = Parsing.parseMeters(fields.distance)
        if (!forceSend) {
            if (prefs.vibeManeuver && maneuver != lastManeuver) vibe = 1
            val limit = prefs.approachMeters
            val before = lastMeters
            if (limit > 0 && meters != null && before != null && meters < limit && before >= limit) vibe = 2
        }
        lastManeuver = maneuver; lastMeters = meters
        testMode = false
        Relay.update(this, state, vibe, launch = starting && prefs.autoLaunch)
    }

    companion object {
        @Volatile var instance: NavListenerService? = null
        @Volatile var lastNavCapture: Capture? = null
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
