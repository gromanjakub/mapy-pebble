package com.mapypebble.companion

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

/** Setup, settings, places and the notification inspector. Plain views, no layout XML. */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var placesBox: LinearLayout
    private lateinit var debugBox: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { refreshStatus(); handler.postDelayed(this, 2000) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(48)) }
        setContentView(ScrollView(this).apply { addView(col); fitsSystemWindows = true })

        col.addView(header("Status"))
        status = TextView(this).also { col.addView(it) }
        col.addView(button("Grant notification access") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) })
        col.addView(button("Allow starting navigation from the watch (display over other apps)") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        col.addView(button("Send test instruction to watch") { sendTest() })
        col.addView(button("Clear test") {
            NavListenerService.testMode = false
            Relay.update(this, WatchState(active = false))
            NavListenerService.instance?.rescan()
        })

        col.addView(header("Settings"))
        col.addView(check("Open the watchapp when navigation starts", prefs.autoLaunch) { prefs.autoLaunch = it })
        col.addView(check("Return to the watchface when navigation ends", prefs.autoClose) { prefs.autoClose = it })
        col.addView(check("Vibrate on a new maneuver", prefs.vibeManeuver) { prefs.vibeManeuver = it })
        val approach = listOf(0, 50, 100, 200, 300, 500)
        col.addView(label("Double vibration before the maneuver"))
        col.addView(spinner(approach.map { if (it == 0) "Off" else "$it m" }, approach.indexOf(prefs.approachMeters).coerceAtLeast(0)) {
            prefs.approachMeters = approach[it]
        })
        col.addView(label("Turn arrow source (see the inspector below)"))
        col.addView(spinner(listOf("Auto", "Image in custom layout", "Large icon", "Small icon", "None"),
            Prefs.ICON_SOURCES.indexOf(prefs.iconSource).coerceAtLeast(0)) {
            prefs.iconSource = Prefs.ICON_SOURCES[it]; NavListenerService.instance?.rescan(); refreshDebug()
        })
        col.addView(check("Invert the arrow image", prefs.invertIcon) { prefs.invertIcon = it; NavListenerService.instance?.rescan() })
        col.addView(check("Remove diacritics (č → c)", prefs.stripDiacritics) { prefs.stripDiacritics = it })
        col.addView(label("Navigation apps to read (package names, comma separated)"))
        col.addView(EditText(this).apply {
            setText(prefs.packages); isSingleLine = true
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(e: Editable?) { prefs.packages = e.toString() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        })

        col.addView(header("Map on the watch (UP button)"))
        col.addView(label("Without an API key the watch gets a picture of the map Mapy.com is showing on this phone " +
            "(screen on, Mapy.com open). Turn on \"Mapy Pebble map picture\" in Accessibility for that."))
        col.addView(button("Open Accessibility settings") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        col.addView(label("Optional, for later: with a Mapy.com REST API key (developer.mapy.com) the phone downloads a " +
            "map of its position instead, which also works with the screen off."))
        col.addView(EditText(this).apply {
            setText(prefs.apiKey); isSingleLine = true; hint = "API key"
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(e: Editable?) { prefs.apiKey = e.toString() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        })
        col.addView(spinner(listOf("Outdoor map", "Basic map", "Aerial", "Winter"),
            Prefs.MAPSETS.indexOf(prefs.mapset).coerceAtLeast(0)) { prefs.mapset = Prefs.MAPSETS[it] })
        col.addView(button("Allow location for the map") { requestLocation() })

        col.addView(header("Places (shown on the watch, SELECT button)"))
        placesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(placesBox)
        col.addView(button("Add place") { addPlaceDialog() })

        col.addView(header("Notification inspector"))
        col.addView(label("Start navigation in Mapy.com, then come back here. This shows what the app reads from the notification."))
        col.addView(button("Refresh") { NavListenerService.instance?.rescan(); refreshDebug() })
        col.addView(button("Copy report") { copyReport() })
        debugBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(debugBox)

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onResume() { super.onResume(); refreshPlaces(); refreshDebug(); handler.post(ticker) }
    override fun onPause() { handler.removeCallbacks(ticker); super.onPause() }

    // ------------------------------------------------------------------ status

    private fun refreshStatus() {
        val access = NavListenerService.hasAccess(this)
        val f = NavListenerService.lastFields
        status.text = buildString {
            append(if (access) "✔ Notification access granted" else "✘ Notification access NOT granted")
            append(if (access && NavListenerService.instance == null) " (listener not running yet)\n" else "\n")
            append(if (Settings.canDrawOverlays(this@MainActivity)) "✔ Can start navigation from the watch directly\n"
                   else "• Starting navigation from the watch will show a notification to tap\n")
            append(if (prefs.apiKey.isEmpty()) (if (ScreenService.instance != null) "✔ Map: picture of the phone screen\n"
                        else "• Map: accessibility service is off\n")
                   else if (MapFetcher.hasLocationPermission(this@MainActivity)) "✔ Map ready\n"
                   else "• Map: location not allowed all the time\n")
            append("Watch link: ${Relay.lastResult}\n")
            val cur = Relay.current
            append(if (cur.active) "Navigating: ${cur.distance} | ${cur.instruction} | ${cur.info}" else "No active navigation")
            if (f == null && access) append("\nNo navigation notification seen yet")
        }
    }

    /** Location has to be granted in two steps: while in use first, then "all the time". */
    private fun requestLocation() {
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        when {
            !fine -> requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 2)
            Build.VERSION.SDK_INT >= 29 && !MapFetcher.hasLocationPermission(this) -> {
                Toast.makeText(this, "Choose \"Allow all the time\" - the watch asks while this app is closed", Toast.LENGTH_LONG).show()
                requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 3)
            }
            else -> Toast.makeText(this, "Location is already allowed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun sendTest() {
        // a left-turn arrow drawn by hand
        val s = 96; val px = IntArray(s * s)
        fun rect(x0: Int, y0: Int, x1: Int, y1: Int) { for (y in y0..y1) for (x in x0..x1) px[y * s + x] = Color.WHITE }
        rect(56, 40, 69, 91); rect(30, 26, 69, 39)
        for (d in 0..27) for (y in 33 - d..33 + d) px[y.coerceIn(0, s - 1) * s + 4 + d] = Color.WHITE
        NavListenerService.testMode = true
        Relay.update(this, WatchState(true, "250 m", "Vinohradská třída", "12 km · 18 min",
            IconMask.convert(px, s, s, Relay.iconSize)), vibe = 1, launch = true)
        Toast.makeText(this, "Sent - check the watch", Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------ places

    private fun refreshPlaces() {
        placesBox.removeAllViews()
        val places = prefs.places
        if (places.isEmpty()) placesBox.addView(label("No places yet."))
        places.forEachIndexed { i, p ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val modeName = mapOf("d" to "car", "b" to "bike", "w" to "walk")[p.mode] ?: p.mode
            row.addView(TextView(this).apply { text = "${p.name}\n${p.target} · $modeName" },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(Button(this).apply { text = "Go"; setOnClickListener { WatchListenerService.startNavigation(this@MainActivity, p) } })
            row.addView(Button(this).apply { text = "✕"; setOnClickListener {
                prefs.places = prefs.places.filterIndexed { j, _ -> j != i }; refreshPlaces(); Relay.placesChanged(this@MainActivity)
            } })
            placesBox.addView(row)
        }
    }

    private fun addPlaceDialog() {
        if (prefs.places.size >= Prefs.MAX_PLACES) { Toast.makeText(this, "At most ${Prefs.MAX_PLACES} places", Toast.LENGTH_SHORT).show(); return }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val name = EditText(this).apply { hint = "Name (e.g. Domů)"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES }
        val target = EditText(this).apply { hint = "50.0812N, 14.4213E  or an address"; inputType = InputType.TYPE_CLASS_TEXT }
        val modes = listOf("d", "b", "w")
        var mode = "d"
        box.addView(name); box.addView(target)
        box.addView(label("Coordinates start navigation right away; an address opens a search in Mapy.com."))
        box.addView(spinner(listOf("Car", "Bike", "Walk"), 0) { mode = modes[it] })
        AlertDialog.Builder(this).setTitle("Add place").setView(box)
            .setPositiveButton("Add") { _, _ ->
                val n = name.text.toString().trim(); val t = target.text.toString().trim()
                if (n.isNotEmpty() && t.isNotEmpty()) {
                    prefs.places = prefs.places + Place(n, t, mode); refreshPlaces(); Relay.placesChanged(this)
                }
            }.setNegativeButton("Cancel", null).show()
    }

    // --------------------------------------------------------------- inspector

    private fun report(): String = buildString {
        val f = NavListenerService.lastFields
        append("Parsed: ").append(f?.toString() ?: "-").append("\n\n")
        NavListenerService.lastNavCapture?.let { append("== navigation notification ==\n").append(it.describe()).append("\n") }
        NavListenerService.lastTrackerCapture?.let { append("== tracker notification ==\n").append(it.describe()).append("\n") }
        NavListenerService.recent.forEach { append("== recent ==\n").append(it.describe()).append("\n") }
    }

    private fun copyReport() {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Mapy Pebble report", report()))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    private fun refreshDebug() {
        debugBox.removeAllViews()
        val cap = NavListenerService.lastNavCapture ?: NavListenerService.recent.firstOrNull()
        if (cap == null) { debugBox.addView(label("Nothing captured yet.")); return }
        val chosen = NotificationReader.pickIcon(cap, prefs.iconSource)
        for (icon in cap.icons) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, dp(4)) }
            row.addView(ImageView(this).apply { setImageBitmap(icon.bitmap); setBackgroundColor(Color.GRAY) }, LinearLayout.LayoutParams(dp(64), dp(64)))
            NotificationReader.toIconData(icon, 96, prefs.invertIcon)?.let { d ->
                row.addView(ImageView(this).apply { setImageBitmap(preview(d)); setBackgroundColor(Color.BLACK) },
                    LinearLayout.LayoutParams(dp(64), dp(64)).apply { leftMargin = dp(8) })
            }
            row.addView(TextView(this).apply {
                text = "${icon.kind}: ${icon.source}" + if (icon === chosen) "\n← sent to watch" else ""
                setPadding(dp(8), 0, 0, 0)
            })
            debugBox.addView(row)
        }
        debugBox.addView(TextView(this).apply { text = report(); typeface = Typeface.MONOSPACE; textSize = 11f; setTextIsSelectable(true) })
    }

    private fun preview(d: IconData): Bitmap {
        val b = Bitmap.createBitmap(d.w, d.h, Bitmap.Config.ARGB_8888)
        for (y in 0 until d.h) for (x in 0 until d.w) if (d.get(x, y)) b.setPixel(x, y, Color.WHITE)
        return b
    }

    // ----------------------------------------------------------------- helpers

    private fun header(t: String) = TextView(this).apply { text = t; textSize = 20f; setTypeface(null, Typeface.BOLD); setPadding(0, dp(20), 0, dp(6)) }
    private fun label(t: String) = TextView(this).apply { text = t; setPadding(0, dp(8), 0, 0) }
    private fun button(t: String, f: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; setOnClickListener { f() }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    }
    private fun check(t: String, v: Boolean, f: (Boolean) -> Unit) = CheckBox(this).apply {
        text = t; isChecked = v; setOnCheckedChangeListener { _, c -> f(c) }
    }
    private fun spinner(items: List<String>, selected: Int, f: (Int) -> Unit) = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(selected, false)
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { f(pos) }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }
}
