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
