package com.mapypebble.companion

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import io.rebble.pebblekit2.client.BasePebbleListenerService
import io.rebble.pebblekit2.common.model.PebbleDictionary
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import io.rebble.pebblekit2.common.model.ReceiveResult
import io.rebble.pebblekit2.common.model.WatchIdentifier
import java.util.UUID

/** Receives messages from the watchapp (handshake, "navigate to place N"). */
class WatchListenerService : BasePebbleListenerService() {
    private fun PebbleDictionary.int(key: UInt): Int? = when (val v = this[key]) {
        is PebbleDictionaryItem.Int32 -> v.value
        is PebbleDictionaryItem.UInt32 -> v.value.toInt()
        is PebbleDictionaryItem.Int16 -> v.value.toInt()
        is PebbleDictionaryItem.UInt16 -> v.value.toInt()
        is PebbleDictionaryItem.Int8 -> v.value.toInt()
        is PebbleDictionaryItem.UInt8 -> v.value.toInt()
        else -> null
    }

    override suspend fun onMessageReceived(watchappUUID: UUID, data: PebbleDictionary, watch: WatchIdentifier): ReceiveResult {
        if (watchappUUID != Relay.APP_UUID) return ReceiveResult.Nack
        Log.d("MapyPebble", "from watch: $data")
        if (data.containsKey(Relay.K_READY)) {
            val before = Relay.iconSize
            Relay.onWatchReady(this, data.int(Relay.K_ICON_SIZE) ?: before)
            // refresh from the live notification (also re-renders the icon for this watch's size)
            Handler(Looper.getMainLooper()).post { NavListenerService.instance?.rescan() }
        }
        data.int(Relay.K_NAVIGATE_TO)?.let { i ->
            Prefs(this).places.getOrNull(i)?.let { startNavigation(this, it) }
        }
        return ReceiveResult.Ack
    }

    override fun onAppClosed(watchappUUID: UUID, watch: WatchIdentifier) {
        if (watchappUUID == Relay.APP_UUID) Relay.onWatchAppClosed()
    }

    companion object {
        private const val CHANNEL = "navigate"

        fun navigationIntent(place: Place): Intent {
            val c = Parsing.parseCoords(place.target)
            val uri = if (c != null) "google.navigation:q=${c.first},${c.second}&mode=${place.mode}"
            else "geo:0,0?q=${Uri.encode(place.target)}"
            return Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        /** Opens Mapy.com navigation to [place]; falls back to a tap-to-start notification. */
        fun startNavigation(ctx: Context, place: Place) {
            val intent = navigationIntent(place)
            val mapy = Intent(intent).setPackage("cz.seznam.mapy")
            val target = if (mapy.resolveActivity(ctx.packageManager) != null) mapy else intent
            try { ctx.startActivity(target) } catch (e: Exception) { Log.w("MapyPebble", "start failed", e) }
            if (ctx is android.app.Activity || Settings.canDrawOverlays(ctx)) return

            // Android blocks activity starts from the background without the overlay permission.
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Start navigation", NotificationManager.IMPORTANCE_HIGH))
            val pi = PendingIntent.getActivity(ctx, 0, target, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            nm.notify(1, android.app.Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_directions)
                .setContentTitle("Navigate to ${place.name}")
                .setContentText("Tap to start navigation in Mapy.com")
                .setContentIntent(pi).setAutoCancel(true).build())
        }
    }
}
