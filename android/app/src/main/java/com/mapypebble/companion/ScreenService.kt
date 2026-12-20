package com.mapypebble.companion

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.os.PowerManager
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Takes a picture of the phone's screen for the watch's map view. Used when no
 * Mapy.com API key is set. Only the navigation app's own screen is ever captured.
 */
class ScreenService : AccessibilityService() {
    override fun onServiceConnected() { instance = this }
    override fun onUnbind(intent: android.content.Intent?): Boolean { if (instance === this) instance = null; return super.onUnbind(intent) }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** A software bitmap of the screen, or a message saying why there is none. */
    suspend fun capture(allowed: Set<String>): Result<Bitmap> {
        if (Build.VERSION.SDK_INT < 30) return fail("Needs Android 11 or newer")
        if (!getSystemService(PowerManager::class.java).isInteractive) return fail("Phone screen is off")
        val front = try { rootInActiveWindow?.packageName?.toString() } catch (e: Exception) { null }
        if (front == null || front !in allowed) return fail("Open Mapy.com on the phone first")
        return suspendCancellableCoroutine { cont ->
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(shot: ScreenshotResult) {
                    val bmp = try {
                        Bitmap.wrapHardwareBuffer(shot.hardwareBuffer, shot.colorSpace)
                            ?.copy(Bitmap.Config.ARGB_8888, false)
                    } catch (t: Throwable) { null } finally { shot.hardwareBuffer.close() }
                    if (cont.isActive) cont.resume(if (bmp != null) Result.success(bmp) else fail("Screen picture unreadable"))
                }
                override fun onFailure(code: Int) {
                    if (cont.isActive) cont.resume(fail(
                        if (code == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) "Too fast, try again" else "Screen capture failed ($code)"))
                }
            })
        }
    }

    private fun fail(msg: String): Result<Bitmap> = Result.failure(IllegalStateException(msg))

    companion object {
        @Volatile var instance: ScreenService? = null
    }
}
