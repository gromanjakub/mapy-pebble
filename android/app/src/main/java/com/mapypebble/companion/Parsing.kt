package com.mapypebble.companion

import java.text.Normalizer

/** Text fields shown on the watch. */
data class NavFields(val distance: String, val instruction: String, val info: String)

/** Pure text heuristics; no Android dependencies so they can be unit tested. */
object Parsing {
    private const val DIST = """\d+(?:[.,]\d+)?\s?(?:km|m|ft|mi|yd)"""
    private val distanceOnly = Regex("""^(?:za|po|in|after)?\s*($DIST)\.?$""", RegexOption.IGNORE_CASE)
    private val distancePrefix =
        Regex("""^(?:za|po|in|after)?\s*($DIST)\b[\s,:–-]*(\S.*)$""", RegexOption.IGNORE_CASE)
    private val timeLike = Regex("""\b\d{1,2}:\d{2}\b|\b\d+\s?(?:min|h|hod|hr)\b""", RegexOption.IGNORE_CASE)
    private val clock = Regex("""\b\d{1,2}:\d{2}\b""")
    private val ignored = setOf(
        "mapy.com", "mapy.cz", "mapy", "navigace", "navigation", "ukončit", "ukončit navigaci",
        "stop", "exit", "end", "end navigation", "zavřít", "close", "•", "·",
    )

    /** "250 m" -> 250, "1,2 km" -> 1200; null when [s] is not a distance. */
    fun parseMeters(s: String): Int? {
        val m = Regex("""(\d+(?:[.,]\d+)?)\s?(km|m|ft|mi|yd)""", RegexOption.IGNORE_CASE).find(s) ?: return null
        val v = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val factor = when (m.groupValues[2].lowercase()) {
            "km" -> 1000.0; "mi" -> 1609.3; "ft" -> 0.3048; "yd" -> 0.9144; else -> 1.0
        }
        return (v * factor).toInt()
    }

    /**
     * Picks the distance to the next maneuver, the instruction/street and the
     * trip summary (ETA, remaining time/distance) out of the notification texts.
     */
    fun extractFields(rawLines: List<String>): NavFields {
        val lines = rawLines.flatMap { it.split('\n') }
            .map { it.trim().replace(Regex("""\s+"""), " ") }
            .filter { it.isNotEmpty() && it.lowercase() !in ignored }
            .distinct()

        val used = HashSet<String>()
        var distance = ""
        var instruction = ""

        // Stand-alone distances: the smallest is the next maneuver, others are trip totals.
        val pure = lines.mapNotNull { l ->
            distanceOnly.find(l)?.let { Triple(l, it.groupValues[1], parseMeters(it.groupValues[1]) ?: 0) }
        }
        val best = pure.minByOrNull { it.third }
        if (best != null) {
            distance = best.second
            used += best.first
        } else {
            for (l in lines) {
                if (timeLike.containsMatchIn(l)) continue
                val m = distancePrefix.find(l) ?: continue
                distance = m.groupValues[1]
                instruction = m.groupValues[2]
                used += l
                break
            }
        }

        val infoParts = ArrayList<String>()
        for (l in lines) {
            if (l in used) continue
            if (timeLike.containsMatchIn(l) || distanceOnly.matches(l)) {
                infoParts += l
                used += l
            }
        }
        if (instruction.isEmpty()) instruction = lines.firstOrNull { it !in used } ?: ""
        // "21:28 příjezd • 46 min • 78 km" -> "46 min · 78 km": the watch shows its own clock,
        // so the arrival time is dropped whenever something else is left to show.
        val pieces = infoParts.flatMap { it.split(Regex("""\s*[•·|]\s*""")) }.filter { it.isNotBlank() }
        val withoutEta = pieces.filterNot { clock.containsMatchIn(it) }
        val info = (withoutEta.ifEmpty { pieces }).take(2).joinToString(" · ")
        return NavFields(distance, instruction, info)
    }

    fun stripDiacritics(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("""\p{Mn}+"""), "")

    /** Cuts [s] so that its UTF-8 form fits in [maxBytes] without splitting a character. */
    fun truncateUtf8(s: String, maxBytes: Int): String {
        var out = s
        while (out.toByteArray(Charsets.UTF_8).size > maxBytes) out = out.dropLast(1)
        return out
    }

    /** Accepts "50.0812, 14.4213", "50.0812N, 14.4213E", "N 50.0812 E 14.4213". Returns lat to lon. */
    fun parseCoords(s: String): Pair<Double, Double>? {
        val m = Regex(
            """^\s*([NSns])?\s*(-?\d{1,2}(?:[.,]\d+)?)\s*°?\s*([NSns])?[\s,;]+([EWew])?\s*(-?\d{1,3}(?:[.,]\d+)?)\s*°?\s*([EWew])?\s*$"""
        ).find(s) ?: return null
        val g = m.groupValues
        // a decimal comma is only accepted when the two numbers are not comma-separated
        var lat = g[2].replace(',', '.').toDoubleOrNull() ?: return null
        var lon = g[5].replace(',', '.').toDoubleOrNull() ?: return null
        if ((g[1] + g[3]).equals("s", true)) lat = -lat
        if ((g[4] + g[6]).equals("w", true)) lon = -lon
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        return lat to lon
    }
}
