package com.mapypebble.companion

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

/** Pure image maths for the watch's 64-colour screen; unit tested. */
object MapImage {
    /**
     * Floyd-Steinberg dither of ARGB pixels to Pebble colours: one byte per pixel,
     * 0b11rrggbb with two bits per channel.
     */
    fun toPebble(argb: IntArray, w: Int, h: Int): ByteArray {
        val out = ByteArray(w * h)
        // error rows for r, g, b; one extra cell each side avoids bounds checks
        var cur = Array(3) { FloatArray(w + 2) }
        var next = Array(3) { FloatArray(w + 2) }
        for (y in 0 until h) {
            for (x in 0 until w) {
                val c = argb[y * w + x]
                var packed = 0xC0
                for (ch in 0..2) {
                    val v = ((c shr (16 - 8 * ch)) and 255) + cur[ch][x + 1]
                    val q = (v / 85f + 0.5f).toInt().coerceIn(0, 3)
                    val err = v - q * 85
                    cur[ch][x + 2] += err * 7 / 16
                    next[ch][x] += err * 3 / 16
                    next[ch][x + 1] += err * 5 / 16
                    next[ch][x + 2] += err * 1 / 16
                    packed = packed or (q shl (4 - 2 * ch))
                }
                out[y * w + x] = packed.toByte()
            }
            val t = cur; cur = next; next = t
            next.forEach { it.fill(0f) }
        }
        return out
    }
}

/** Fetches a static map around the phone's position and streams it to the watch. */
object MapFetcher {
    private const val TAG = "MapyPebble"
    private const val CHUNK = 1800
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    fun hasLocationPermission(ctx: Context): Boolean {
        fun ok(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        val fg = ok(Manifest.permission.ACCESS_FINE_LOCATION) || ok(Manifest.permission.ACCESS_COARSE_LOCATION)
        // the request comes from the watch while this app is in the background
        return fg && (Build.VERSION.SDK_INT < 29 || ok(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
    }

    /** [id] 0 cancels whatever is being sent. */
    @Synchronized
    fun request(ctx: Context, id: Int, w: Int, h: Int, zoom: Int) {
        job?.cancel()
        if (id == 0) return
        val app = ctx.applicationContext
        job = scope.launch {
            suspend fun fail(msg: String) {
                Log.w(TAG, "map: $msg")
                Relay.sendDirect(app, mapOf(Relay.K_MAP_REQUEST to PebbleDictionaryItem.Int32(id),
                    Relay.K_MAP_ERROR to PebbleDictionaryItem.Text(msg)))
            }
            try {
                val prefs = Prefs(app)
                if (w !in 10..400 || h !in 10..400) return@launch fail("Bad map size")
                val pixels = if (prefs.apiKey.isEmpty()) {
                    // No API key: send a picture of what Mapy.com shows on the phone right now.
                    val service = ScreenService.instance
                        ?: return@launch fail("Turn on \"Mapy Pebble map picture\" in Accessibility")
                    val shot = service.capture(prefs.packageSet).getOrElse { return@launch fail(it.message ?: "Screen capture failed") }
                    cropForWatch(shot, w, h, zoom, NavListenerService.instance?.isNavigating == true)
                } else {
                    if (!hasLocationPermission(app)) return@launch fail("Allow location \"all the time\" in the phone app")
                    val loc = locate(app) ?: return@launch fail("No position yet")
                    download(prefs, loc, w, h, zoom.coerceIn(1, 19)) { return@launch fail(it) }
                }
                val data = MapImage.toPebble(pixels, w, h)
                var off = 0
                while (off < data.size && isActive) {
                    val end = minOf(off + CHUNK, data.size)
                    val ok = Relay.sendDirect(app, mapOf(
                        Relay.K_MAP_REQUEST to PebbleDictionaryItem.Int32(id),
                        Relay.K_MAP_OFFSET to PebbleDictionaryItem.Int32(off),
                        Relay.K_MAP_DATA to PebbleDictionaryItem.Bytes(data.copyOfRange(off, end))))
                    if (!ok) { Log.w(TAG, "map: chunk at $off not delivered, giving up"); return@launch }
                    off = end
                }
                Log.d(TAG, "map: sent ${data.size} bytes")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                fail("Map failed: ${t.javaClass.simpleName}")
            }
        }
    }

    /** Fraction of the screen width shown on the watch at each zoom step (15 = everything). */
    fun cropFraction(zoom: Int): Float = 1f / (1 shl (zoom - 15).coerceIn(0, 3))

    /**
     * Part of a [sw]x[sh] screen to show on a [w]x[h] watch: left, top, width, height.
     *
     * While navigating, Mapy.com draws the position arrow low on the screen (about 79 % down,
     * measured on a 1220x2712 phone) between a panel at the top and one at the bottom, so the
     * cut is placed to keep the arrow in its lower part with the road ahead above it.
     * Otherwise the position is in the middle of the screen. Zooming in narrows the cut.
     */
    fun cropRect(sw: Int, sh: Int, w: Int, h: Int, zoom: Int, navigating: Boolean): IntArray {
        val cw = (sw * cropFraction(zoom)).toInt().coerceIn(minOf(w / 2, sw), sw)
        val ch = (cw.toLong() * h / w).toInt().coerceAtMost(sh)
        val x = (sw - cw) / 2
        val y = if (navigating) {
            val arrow = sh * 0.79f
            val lowest = (sh * 0.87f).toInt() - ch          // do not include the bottom panel
            (arrow - ch * 0.75f).toInt().coerceAtMost(lowest)
        } else (sh - ch) / 2
        return intArrayOf(x, y.coerceIn(0, sh - ch), cw, ch)
    }

    private fun cropForWatch(shot: Bitmap, w: Int, h: Int, zoom: Int, navigating: Boolean): IntArray {
        val (x, y, cw, ch) = cropRect(shot.width, shot.height, w, h, zoom, navigating)
        val part = Bitmap.createBitmap(shot, x, y, cw, ch)
        val small = Bitmap.createScaledBitmap(part, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        return px
    }

    @Suppress("MissingPermission")
    private suspend fun locate(ctx: Context): Location? {
        val lm = ctx.getSystemService(LocationManager::class.java)
        val providers = try { lm.getProviders(true) } catch (e: Exception) { emptyList() }
        fun age(l: Location) = (SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000
        val last = providers.mapNotNull { try { lm.getLastKnownLocation(it) } catch (e: Exception) { null } }
            .minByOrNull { age(it) }
        if (last != null && age(last) < 30_000) return last   // fresh enough (e.g. navigation is running)
        if (Build.VERSION.SDK_INT >= 30) {
            val provider = listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .firstOrNull { it in providers }
            if (provider != null) {
                val fresh = withTimeoutOrNull(10_000) {
                    suspendCancellableCoroutine<Location?> { cont ->
                        val signal = android.os.CancellationSignal()
                        cont.invokeOnCancellation { signal.cancel() }
                        lm.getCurrentLocation(provider, signal, ctx.mainExecutor) { if (cont.isActive) cont.resume(it) }
                    }
                }
                if (fresh != null) return fresh
            }
        }
        return last
    }

    private inline fun download(prefs: Prefs, loc: Location, w: Int, h: Int, zoom: Int, fail: (String) -> Nothing): IntArray {
        val pos = "%.6f,%.6f".format(java.util.Locale.US, loc.longitude, loc.latitude)
        val url = Uri.parse("https://api.mapy.com/v1/static/map").buildUpon()
            .appendQueryParameter("lon", pos.substringBefore(','))
            .appendQueryParameter("lat", pos.substringAfter(','))
            .appendQueryParameter("zoom", zoom.toString())
            .appendQueryParameter("width", w.toString())
            .appendQueryParameter("height", h.toString())
            .appendQueryParameter("mapset", prefs.mapset)
            .appendQueryParameter("format", "png")
            .appendQueryParameter("markers", "color:red;size:normal;$pos")
            .build().toString()
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000; conn.readTimeout = 15_000
            conn.setRequestProperty("X-Mapy-Api-Key", prefs.apiKey)
            val code = conn.responseCode
            if (code == 401 || code == 403) fail("Mapy.com API key rejected")
            if (code != 200) fail("Map server error $code")
            var bmp = conn.inputStream.use { BitmapFactory.decodeStream(it) } ?: fail("Map image unreadable")
            if (bmp.width != w || bmp.height != h) bmp = Bitmap.createScaledBitmap(bmp, w, h, true)
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            return px
        } finally {
            conn.disconnect()
        }
    }
}
