package com.linkme.androidbridge.service

import android.content.Context
import com.linkme.androidbridge.core.protocol.DeviceCommandPayload
import com.linkme.androidbridge.core.protocol.NotificationEventPayload
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class NotificationAddonStatus {
    NOT_INSTALLED,
    INSTALLED_NEEDS_PERMISSION,
    ACTIVE
}

/**
 * Notification bridge for the single unified `AndroidBridge.apk`.
 *
 * Play Protect note: this app ships NO `NotificationListenerService` and no add-on APK. Mirroring
 * runs through [ShizukuNotificationMirror] (Shizuku shell `dumpsys notification --noredact`), so the
 * release manifest stays free of `BIND_NOTIFICATION_LISTENER_SERVICE`.
 */
object NotificationCompanionBridge {
    const val CORE_PACKAGE_NAME = "com.linkme.androidbridge"
    private const val MAX_IPC_JSON_BYTES = 256 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    var onNotificationEvent: ((NotificationEventPayload) -> Unit)? = null

    private val _recentFeed = MutableStateFlow<List<NotificationEventPayload>>(emptyList())
    val recentFeed: StateFlow<List<NotificationEventPayload>> = _recentFeed.asStateFlow()

    fun inspectAddonStatus(@Suppress("UNUSED_PARAMETER") context: Context): NotificationAddonStatus {
        return if (ShizukuNotificationMirror.isShizukuReady()) {
            NotificationAddonStatus.ACTIVE
        } else {
            NotificationAddonStatus.INSTALLED_NEEDS_PERMISSION
        }
    }

    fun dispatchIncomingEvent(event: NotificationEventPayload) {
        if (event.packageName == CORE_PACKAGE_NAME) {
            return
        }
        val current = _recentFeed.value.toMutableList()
        current.removeAll { it.sbnKey == event.sbnKey }
        if (event.action == "POST") {
            current.add(0, event)
            if (current.size > 20) {
                current.subList(20, current.size).clear()
            }
        }
        _recentFeed.value = current
        onNotificationEvent?.invoke(event)
    }

    fun dispatchDeviceCommand(context: Context, command: DeviceCommandPayload): Boolean {
        return ShizukuNotificationMirror.handleDeviceCommand(command)
    }

    fun clearFeed() {
        _recentFeed.value = emptyList()
    }

    fun encodeNotificationEventJson(payload: NotificationEventPayload): String {
        val encoded = json.encodeToString(payload)
        require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_IPC_JSON_BYTES) {
            "Notification IPC payload exceeds 256 KB"
        }
        return encoded
    }

    fun decodeNotificationEventJson(rawJson: String?): NotificationEventPayload? {
        if (rawJson.isNullOrBlank()) return null
        if (rawJson.toByteArray(Charsets.UTF_8).size > MAX_IPC_JSON_BYTES) return null
        return runCatching { json.decodeFromString<NotificationEventPayload>(rawJson) }.getOrNull()
    }

    fun encodeDeviceCommandJson(command: DeviceCommandPayload): String {
        val encoded = json.encodeToString(command)
        require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_IPC_JSON_BYTES) {
            "Device command IPC payload exceeds 256 KB"
        }
        return encoded
    }

    fun decodeDeviceCommandJson(rawJson: String?): DeviceCommandPayload? {
        if (rawJson.isNullOrBlank()) return null
        if (rawJson.toByteArray(Charsets.UTF_8).size > MAX_IPC_JSON_BYTES) return null
        return runCatching { json.decodeFromString<DeviceCommandPayload>(rawJson) }.getOrNull()
    }
}
