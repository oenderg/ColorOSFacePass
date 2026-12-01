package io.github.yukino1111.colorosfacepass.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.yukino1111.colorosfacepass.R

/**
 * Shared by the module app (creates the channel, checks what the user must allow) and the
 * system_server hook (posts the Live Update as this app).
 */
object FaceHintNotifications {
    const val CHANNEL_ID = "face_hint"
    const val NOTIFICATION_ID = 4096
    const val PROMOTION_SETTINGS_ACTION = "android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS"
    const val MODULE_PACKAGE = "io.github.yukino1111.colorosfacepass"

    /** Broadcast to system_server (package "android"): turn on Live updates for the module app. */
    const val ACTION_ALLOW_LIVE_UPDATES = "io.github.yukino1111.colorosfacepass.action.ALLOW_LIVE_UPDATES"

    /** Signature permission declared by the module app; only it can send [ACTION_ALLOW_LIVE_UPDATES]. */
    const val PERMISSION_MODULE_CONTROL = "io.github.yukino1111.colorosfacepass.permission.MODULE_CONTROL"

    enum class Blocker { NONE, NOTIFICATIONS, LIVE_UPDATES }

    /** Silent, default importance: Live Updates need importance above LOW. */
    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.face_hint_channel), NotificationManager.IMPORTANCE_DEFAULT)
                .apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                },
        )
    }

    /** What still stops the hint from reaching Fluid Cloud. */
    fun blocker(context: Context): Blocker {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return Blocker.NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT >= 36) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm != null && !nm.canPostPromotedNotifications()) return Blocker.LIVE_UPDATES
        }
        return Blocker.NONE
    }
}
