package com.example.assistant

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Best-effort Accessibility Service for Quick Settings Wi-Fi / Bluetooth tile actuation.
 *
 * When enabled by the user in the Setup Wizard (after allowing Restricted Settings on
 * Android 13+ for sideloaded APKs), attempts to locate and click the matching Quick Settings
 * tile strictly inside `com.android.systemui`. If not connected or the OEM Quick Settings layout
 * doesn't expose the tile, returns `false` immediately so `SkyTaskExecutor` uses the guaranteed
 * `Settings.Panel.ACTION_INTERNET_CONNECTIVITY` or `Settings.ACTION_BLUETOOTH_SETTINGS` fallback.
 *
 * Callers must invoke [tryToggleQuickSettingTile] off the Main thread (A19).
 */
class SkyAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Passive; only acts when invoked by user voice command via tryToggleQuickSettingTile
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: Intent?): Boolean {
        // A28: Clear instance when unbound by the system even before onDestroy() runs.
        if (activeInstance === this) {
            activeInstance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    private fun clickQuickSettingByLabels(vararg labels: String): Boolean {
        var root: AccessibilityNodeInfo? = null
        return try {
            root = rootInActiveWindow ?: return false
            // A6: Only interact with SystemUI Quick Settings tiles, never arbitrary foreground apps.
            if (root.packageName?.toString() != SYSTEM_UI_PACKAGE) {
                return false
            }
            for (label in labels) {
                val nodes = root.findAccessibilityNodeInfosByText(label) ?: continue
                try {
                    for (node in nodes) {
                        if (tryClickNodeOrAncestor(node, maxLevels = 3)) {
                            return true
                        }
                    }
                } finally {
                    for (node in nodes) {
                        recycleIfNeeded(node)
                    }
                }
            }
            false
        } catch (t: Throwable) {
            Log.w(TAG, "clickQuickSettingByLabels failed", t)
            false
        } finally {
            recycleIfNeeded(root)
        }
    }

    /** A18: Walks up to [maxLevels] ancestors looking for a clickable Quick Settings tile container. */
    private fun tryClickNodeOrAncestor(node: AccessibilityNodeInfo, maxLevels: Int): Boolean {
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        var currentParent: AccessibilityNodeInfo? = node.parent
        var level = 1
        while (currentParent != null && level <= maxLevels) {
            val parent = currentParent
            if (parent.isClickable) {
                return try {
                    parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } finally {
                    recycleIfNeeded(parent)
                }
            } else {
                val up = parent.parent
                recycleIfNeeded(parent)
                currentParent = up
            }
            level++
        }
        recycleIfNeeded(currentParent)
        return false
    }

    private fun recycleIfNeeded(node: AccessibilityNodeInfo?) {
        if (node == null) return
        // A17: Recycling is required on API 26-32 and deprecated/no-op on API 33+.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                @Suppress("DEPRECATION")
                node.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "SkyAccessibilitySvc"
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"

        @Volatile
        private var activeInstance: SkyAccessibilityService? = null

        fun isInstanceConnected(): Boolean = activeInstance != null

        fun tryToggleQuickSettingTile(vararg labels: String): Boolean {
            val service = activeInstance ?: return false
            return service.clickQuickSettingByLabels(*labels)
        }
    }
}
