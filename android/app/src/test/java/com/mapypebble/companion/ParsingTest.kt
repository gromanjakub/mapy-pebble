package com.mapypebble.companion

import org.junit.Assert.*
import org.junit.Test

class ParsingTest {
    @Test fun separateLines() {
        val f = Parsing.extractFields(listOf("Mapy.com", "12 km", "250 m", "Vinohradská", "18 min", "14:32"))
        assertEquals(NavFields("250 m", "Vinohradská", "12 km · 18 min"), f)
    }
    @Test fun googleStyle() {
        val f = Parsing.extractFields(listOf("200 m", "Main St", "12:40 · 5 min · 1.2 km"))
        assertEquals(NavFields("200 m", "Main St", "5 min · 1.2 km"), f)
    }
    @Test fun sentence() {
        val f = Parsing.extractFields(listOf("Mapy.cz", "Za 300 m odbočte vlevo na Hlavní", "Příjezd 14:32, 12 min"))
        assertEquals(NavFields("300 m", "odbočte vlevo na Hlavní", "Příjezd 14:32, 12 min"), f)
    }
    @Test fun realMapyNotification() {
        // captured from Mapy.com on Android 17: title + two-line text, arrow in the large icon
        val f = Parsing.extractFields(listOf("40 m", "Polská\n21:28 příjezd • 46 min • 78 km"))
        assertEquals(NavFields("40 m", "Polská", "46 min · 78 km"), f)
        val g = Parsing.extractFields(listOf("40 m", "21:28 příjezd • 46 min • 78 km"))
        assertEquals(NavFields("40 m", "", "46 min · 78 km"), g)
    }
    @Test fun durationWithColonIsNotArrivalTime() {
        val f = Parsing.extractFields(listOf("1,2 km", "D1\n21:28 příjezd • 1:46 h • 178 km"))
        assertEquals(NavFields("1,2 km", "D1", "1:46 h · 178 km"), f)
        val g = Parsing.extractFields(listOf("300 m", "Hlavní\n9:05 PM arrival • 1 h 5 min • 80 mi"))
        assertEquals(NavFields("300 m", "Hlavní", "1 h 5 min · 80 mi"), g)
    }
    @Test fun navigationDetection() {
        val nav = "1_NavigationChannel"
        assertTrue(Parsing.isNavigation(Parsing.MAPY, true, null, nav, true))
        assertTrue(Parsing.isNavigation(Parsing.MAPY, true, null, nav, false))      // e.g. "recalculating"
        assertFalse(Parsing.isNavigation(Parsing.MAPY, true, null, "3_TrackerChannel", true))  // activity tracker
        assertFalse(Parsing.isNavigation(Parsing.MAPY, false, null, nav, true))
        assertTrue(Parsing.isNavigation("com.google.android.apps.maps", true, "navigation", "x", false))
        assertTrue(Parsing.isNavigation("net.osmand", true, null, "misc", true))
        assertFalse(Parsing.isNavigation("net.osmand", true, null, "misc", false))
    }
    @Test fun noBreakSpaces() {
        val f = Parsing.extractFields(listOf("40\u00A0m", "Polská\n21:28 příjezd • 46\u00A0min • 78\u202Fkm"))
        assertEquals(NavFields("40 m", "Polská", "46 min · 78 km"), f)
    }
    @Test fun rerouting() {
        // both captured from Mapy.com while it recalculated the route
        val f = Parsing.extractFields(listOf("-1 m", "Přepočítávám trasu…"))
        assertEquals(NavFields("", "Přepočítávám trasu…", "", rerouting = true), f)
        val g = Parsing.extractFields(listOf("40 m", "Polská\nPřepočítávám trasu…"))
        assertEquals(NavFields("40 m", "Polská", "Přepočítávám trasu…"), g)
    }
    @Test fun arrivalTime() {
        assertEquals("21:28", Parsing.extractFields(listOf("40 m", "Polská\n21:28 příjezd • 1:46 h • 78 km")).eta)
        assertEquals("", Parsing.extractFields(listOf("-1 m", "Přepočítávám trasu…")).eta)
    }
    @Test fun tracker() {
        assertTrue(Parsing.isTracker(Parsing.MAPY, true, "3_TrackerChannel"))
        assertFalse(Parsing.isTracker(Parsing.MAPY, true, "1_NavigationChannel"))
        val f = Parsing.extractTracker(listOf("Záznam aktivity", "5,2 km • 0:35:12"))
        assertEquals(NavFields("5,2 km", "Záznam aktivity", "0:35:12"), f)
    }
    @Test fun dither() {
        val white = MapImage.toPebble(IntArray(12) { 0xFFFFFFFF.toInt() }, 4, 3)
        assertTrue(white.all { it == 0xFF.toByte() })
        val black = MapImage.toPebble(IntArray(12) { 0xFF000000.toInt() }, 4, 3)
        assertTrue(black.all { it == 0xC0.toByte() })
        val red = MapImage.toPebble(IntArray(4) { 0xFFFF0000.toInt() }, 2, 2)
        assertTrue(red.all { it == 0xF0.toByte() })
        // mid grey averages out between the two nearest levels
        val grey = MapImage.toPebble(IntArray(400) { 0xFF808080.toInt() }, 20, 20)
        val mean = grey.map { (it.toInt() and 3) * 85 }.average()
        assertTrue(mean in 120.0..136.0)
    }
    @Test fun screenCropZoom() {
        assertEquals(1f, MapFetcher.cropFraction(15)); assertEquals(1f, MapFetcher.cropFraction(10))
        assertEquals(0.5f, MapFetcher.cropFraction(16)); assertEquals(0.125f, MapFetcher.cropFraction(19))
    }
    @Test fun screenCropFollowsTheArrow() {
        // 1220x2712 phone, 200x228 watch: the arrow sits at y = 2142 while navigating
        val nav = MapFetcher.cropRect(1220, 2712, 200, 228, 15, true)
        assertEquals(0, nav[0]); assertEquals(1220, nav[2]); assertEquals(1390, nav[3])
        assertTrue(2142 in nav[1] + nav[3] / 2..nav[1] + nav[3])       // arrow in the lower half
        assertTrue(nav[1] + nav[3] <= 2712 * 0.87f + 1)                // bottom panel left out
        val zoomed = MapFetcher.cropRect(1220, 2712, 200, 228, 17, true)
        assertEquals(305, zoomed[2])
        assertTrue(2142 in zoomed[1] + zoomed[3] / 2..zoomed[1] + zoomed[3])
        val browse = MapFetcher.cropRect(1220, 2712, 200, 228, 15, false)
        assertEquals((2712 - 1390) / 2, browse[1])
    }
    @Test fun minutesAreNotMeters() {
        val f = Parsing.extractFields(listOf("12 min", "Pokračujte rovně"))
        assertEquals(NavFields("", "Pokračujte rovně", "12 min"), f)
    }
    @Test fun meters() {
        assertEquals(1200, Parsing.parseMeters("1,2 km")); assertEquals(250, Parsing.parseMeters("250 m"))
        assertNull(Parsing.parseMeters("Hlavní"))
    }
    @Test fun coords() {
        assertEquals(50.0812 to 14.4213, Parsing.parseCoords("50.0812, 14.4213"))
        assertEquals(50.0812 to 14.4213, Parsing.parseCoords("50.0812N, 14.4213E"))
        assertEquals(-33.5 to -70.25, Parsing.parseCoords("S 33.5 W 70.25"))
        assertNull(Parsing.parseCoords("Václavské náměstí 1"))
    }
    @Test fun utf8() { assertEquals("áá", Parsing.truncateUtf8("ááá", 5)) }

    private fun img(w: Int, h: Int, f: (Int, Int) -> Int) = IntArray(w * h) { f(it % w, it / w) }
    private val T = 0; private val WHITE = 0xFFFFFFFF.toInt(); private val GREEN = 0xFF00A000.toInt()

    @Test fun glyphOnTransparent() {
        val a = img(40, 40) { x, y -> if (x in 10..19 && y in 5..34) WHITE else T }
        val i = IconMask.convert(a, 40, 40, 96)!!
        assertEquals(32, i.w); assertEquals(96, i.h)
        assertTrue(i.get(0, 0)); assertTrue(i.get(31, 95))
    }
    @Test fun arrowOnBadge() {
        // green disc-ish badge with a white bar inside -> only the bar is foreground
        val a = img(40, 40) { x, y -> if (x in 18..21 && y in 10..29) WHITE else if (x in 4..35 && y in 4..35) GREEN else T }
        val i = IconMask.convert(a, 40, 40, 64)!!
        assertEquals(64, i.h); assertTrue(i.w in 12..14)
    }
    @Test fun opaqueImage() {
        val a = img(40, 40) { x, y -> if (x in 10..29 && y in 15..24) 0xFF000000.toInt() else WHITE }
        val i = IconMask.convert(a, 40, 40, 64)!!
        assertEquals(64, i.w); assertEquals(32, i.h)
    }
    @Test fun empty() { assertNull(IconMask.convert(IntArray(100), 10, 10, 64)) }
}
