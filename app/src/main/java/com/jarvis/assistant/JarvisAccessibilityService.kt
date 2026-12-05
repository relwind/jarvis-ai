package com.jarvis.assistant

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Optional, user-enabled accessibility bridge.
 *
 * It does not record screen contents or send UI text anywhere. Its only
 * interactive control is a small allowlist of media play/pause labels.
 */
class JarvisAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile private var activeService: JarvisAccessibilityService? = null

        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val expected = ComponentName(context, JarvisAccessibilityService::class.java)
                .flattenToString()
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }

        fun navigate(action: Int): Boolean =
            activeService?.runOnServiceThread { it.performGlobalAction(action) } ?: false

        fun clickMediaControl(resume: Boolean): Boolean =
            activeService?.runOnServiceThread { it.findAndClickMediaControl(resume) } ?: false
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeService = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Deliberately do not collect, log, or transmit screen text.
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (activeService === this) activeService = null
        super.onDestroy()
    }

    private fun runOnServiceThread(action: (JarvisAccessibilityService) -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return action(this)
        val latch = CountDownLatch(1)
        var result = false
        mainHandler.post {
            try {
                result = action(this)
            } finally {
                latch.countDown()
            }
        }
        return try {
            latch.await(1500L, TimeUnit.MILLISECONDS) && result
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun findAndClickMediaControl(resume: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val labels = if (resume) {
            listOf("reprendre", "lecture", "play", "resume")
        } else {
            listOf("pause", "mettre en pause", "mettre la lecture en pause")
        }

        for (label in labels) {
            val matches = try {
                root.findAccessibilityNodeInfosByText(label)
            } catch (_: Exception) {
                emptyList<AccessibilityNodeInfo>()
            }
            for (match in matches) {
                if (!match.isVisibleToUser) continue
                var clickable: AccessibilityNodeInfo? = match
                var depth = 0
                while (clickable != null && !clickable.isClickable && depth < 5) {
                    clickable = clickable.parent
                    depth++
                }
                if (clickable?.isClickable == true) {
                    val clicked = try {
                        clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    } catch (_: Exception) {
                        false
                    }
                    if (clicked) return true
                }
            }
        }
        return false
    }
}
