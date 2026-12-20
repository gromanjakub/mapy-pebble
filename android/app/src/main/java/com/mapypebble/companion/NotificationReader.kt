package com.mapypebble.companion

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView

class LabeledText(val source: String, val text: String)
class LabeledIcon(val source: String, val kind: String, val bitmap: Bitmap)

/** Everything we could read from one notification; also what the debug screen shows. */
class Capture(
    val time: Long,
    val pkg: String,
    val key: String,
    val ongoing: Boolean,
    val category: String?,
    val channel: String?,
    val texts: List<LabeledText>,
    val icons: List<LabeledIcon>,
    val extrasDump: String,
    /** Trip progress in percent from a progress-style notification, -1 when absent. */
    val progress: Int = -1,
) {
    fun describe(): String = buildString {
        append("pkg=$pkg ongoing=$ongoing category=$category channel=$channel\n")
        append("-- texts --\n")
        texts.forEach { append("[${it.source}] ${it.text}\n") }
        append("-- icons --\n")
        icons.forEach { append("[${it.kind}:${it.source}] ${it.bitmap.width}x${it.bitmap.height}\n") }
        append("-- extras --\n").append(extrasDump)
    }
}

object NotificationReader {
    private const val RENDER = 192
    private val arrowHints = listOf("arrow", "direction", "maneuver", "manoeuvre", "turn", "command", "navig", "sign")

    fun read(ctx: Context, sbn: StatusBarNotification): Capture {
        val n = sbn.notification
        val ex = n.extras
        val texts = ArrayList<LabeledText>()
        val icons = ArrayList<LabeledIcon>()

        for (k in listOf(
            Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT,
            Notification.EXTRA_BIG_TEXT, Notification.EXTRA_INFO_TEXT, Notification.EXTRA_SUMMARY_TEXT,
            Notification.EXTRA_TITLE_BIG,
        )) ex.getCharSequence(k)?.toString()?.takeIf { it.isNotBlank() }?.let { texts += LabeledText(k, it) }

        val pkgRes by lazy { try { ctx.createPackageContext(sbn.packageName, 0).resources } catch (e: Exception) { null } }
        @Suppress("DEPRECATION")
        val views = listOf("contentView" to n.contentView, "bigContentView" to n.bigContentView,
            "headsUpContentView" to n.headsUpContentView)
        for ((label, rv) in views) {
            val root = inflate(ctx, rv ?: continue) ?: continue
            walk(root) { v ->
                if (v.visibility != View.VISIBLE) return@walk
                val idName = if (v.id != View.NO_ID) try { pkgRes?.getResourceEntryName(v.id) } catch (e: Exception) { null } else null
                val src = "$label/${idName ?: v.javaClass.simpleName}"
                if (v is TextView) v.text?.toString()?.takeIf { it.isNotBlank() }?.let { texts += LabeledText(src, it) }
                if (v is ImageView) v.drawable?.let { d -> render(d)?.let { icons += LabeledIcon(src, "view", it) } }
            }
        }
        try { n.getLargeIcon()?.loadDrawable(ctx)?.let { render(it) }?.let { icons += LabeledIcon("largeIcon", "large", it) } } catch (e: Exception) {}
        try { n.smallIcon?.loadDrawable(ctx)?.let { render(it) }?.let { icons += LabeledIcon("smallIcon", "small", it) } } catch (e: Exception) {}

        val max = ex.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val progress = if (max > 0 && !ex.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false))
            (ex.getInt(Notification.EXTRA_PROGRESS, 0) * 100L / max).toInt().coerceIn(0, 100) else -1

        val dump = buildString {
            for (k in ex.keySet().sorted()) {
                // unparcelling an app-specific value can throw; the rest is still useful
                val v = try { @Suppress("DEPRECATION") ex.get(k)?.toString()?.take(200) } catch (t: Throwable) { "<unreadable: ${t.javaClass.simpleName}>" }
                append(k).append(" = ").append(v).append('\n')
            }
        }
        return Capture(
            System.currentTimeMillis(), sbn.packageName, sbn.key,
            sbn.isOngoing || (n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0,
            n.category, n.channelId, texts, icons, dump, progress,
        )
    }

    /** Picks the turn-arrow image according to the "icon source" setting. */
    fun pickIcon(c: Capture, source: String): LabeledIcon? {
        fun viewIcon(): LabeledIcon? {
            val v = c.icons.filter { it.kind == "view" }
            return v.firstOrNull { i -> arrowHints.any { i.source.lowercase().contains(it) } } ?: v.firstOrNull()
        }
        fun of(kind: String) = c.icons.firstOrNull { it.kind == kind }
        return when (source) {
            "view" -> viewIcon()
            "large" -> of("large")
            "small" -> of("small")
            "none" -> null
            else -> viewIcon() ?: of("large")
        }
    }

    fun toIconData(icon: LabeledIcon, size: Int, invert: Boolean): IconData? {
        val b = icon.bitmap
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        return IconMask.convert(px, b.width, b.height, size, invert)
    }

    private fun inflate(ctx: Context, rv: RemoteViews): View? =
        try { rv.apply(ctx.applicationContext, FrameLayout(ctx)) } catch (e: Throwable) { null }

    private fun walk(v: View, f: (View) -> Unit) {
        f(v)
        if (v is ViewGroup && v.visibility == View.VISIBLE) for (i in 0 until v.childCount) walk(v.getChildAt(i), f)
    }

    private fun render(d: Drawable): Bitmap? = try {
        val iw = d.intrinsicWidth.takeIf { it > 0 } ?: RENDER
        val ih = d.intrinsicHeight.takeIf { it > 0 } ?: RENDER
        val s = RENDER.toFloat() / maxOf(iw, ih)
        val w = maxOf(1, (iw * s).toInt()); val h = maxOf(1, (ih * s).toInt())
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val copy = d.constantState?.newDrawable()?.mutate() ?: d
        copy.setBounds(0, 0, w, h)
        copy.draw(Canvas(b))
        b
    } catch (e: Throwable) { null }
}
