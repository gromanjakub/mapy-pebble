package com.mapypebble.companion

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class Place(val name: String, val target: String, val mode: String)

class Prefs(ctx: Context) {
    val sp: SharedPreferences = ctx.applicationContext.getSharedPreferences("prefs", Context.MODE_PRIVATE)

    var autoLaunch: Boolean
        get() = sp.getBoolean("autoLaunch", true)
        set(v) = sp.edit().putBoolean("autoLaunch", v).apply()
    var vibeManeuver: Boolean
        get() = sp.getBoolean("vibeManeuver", true)
        set(v) = sp.edit().putBoolean("vibeManeuver", v).apply()
    /** Metres before a maneuver at which the watch double-buzzes; 0 = off. */
    var approachMeters: Int
        get() = sp.getInt("approachMeters", 100)
        set(v) = sp.edit().putInt("approachMeters", v).apply()
    /** Send the watch back to the watchface when a navigation that opened the app ends. */
    var autoClose: Boolean
        get() = sp.getBoolean("autoClose", true)
        set(v) = sp.edit().putBoolean("autoClose", v).apply()
    /** Mapy.com REST API key for the map view (developer.mapy.com). */
    var apiKey: String
        get() = sp.getString("apiKey", "")!!
        set(v) = sp.edit().putString("apiKey", v.trim()).apply()
    /** The user's own key, or the one built into this APK (see app/build.gradle.kts). */
    val effectiveApiKey: String get() = apiKey.ifEmpty { BuildConfig.MAPY_API_KEY }
    var mapset: String
        get() = sp.getString("mapset", "outdoor")!!
        set(v) = sp.edit().putString("mapset", v).apply()
    var stripDiacritics: Boolean
        get() = sp.getBoolean("stripDiacritics", false)
        set(v) = sp.edit().putBoolean("stripDiacritics", v).apply()
    var invertIcon: Boolean
        get() = sp.getBoolean("invertIcon", false)
        set(v) = sp.edit().putBoolean("invertIcon", v).apply()
    /** One of [ICON_SOURCES]. */
    var iconSource: String
        get() = sp.getString("iconSource", "auto")!!
        set(v) = sp.edit().putString("iconSource", v).apply()
    /** Comma separated packages whose navigation notifications are relayed. */
    var packages: String
        get() = sp.getString("packages", "cz.seznam.mapy")!!
        set(v) = sp.edit().putString("packages", v).apply()
    val packageSet: Set<String> get() = packages.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** Icon size the watch asked for in its last handshake. */
    var iconSize: Int
        get() = sp.getInt("iconSize", 96)
        set(v) = sp.edit().putInt("iconSize", v).apply()

    var places: List<Place>
        get() = try {
            val a = JSONArray(sp.getString("places", "[]"))
            (0 until a.length()).map { a.getJSONObject(it) }
                .map { Place(it.getString("name"), it.getString("target"), it.optString("mode", "d")) }
        } catch (e: Exception) { emptyList() }
        set(v) {
            val a = JSONArray()
            v.forEach { a.put(JSONObject().put("name", it.name).put("target", it.target).put("mode", it.mode)) }
            sp.edit().putString("places", a.toString()).apply()
        }

    companion object {
        val ICON_SOURCES = listOf("auto", "view", "large", "small", "none")
        const val MAX_PLACES = 12
        val MAPSETS = listOf("outdoor", "basic", "aerial", "winter")
    }
}
