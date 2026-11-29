package com.linkme.androidbridge.service

import com.linkme.androidbridge.core.protocol.DeviceCommandPayload
import com.linkme.androidbridge.core.protocol.NotificationEventPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Abstracts inline-reply execution so notification routing stays unit-testable without Android
 * framework mocks. The Shizuku mirror cannot synthesize `RemoteInput` replies, so it registers no
 * executor and mirrors notifications read-only (`canReply = false`).
 */
interface ReplyActionExecutor {
    fun executeReply(replyText: String): Boolean
}

/**
 * Feature 4: pure Kotlin notification filtering and reply router.
 *
 * Play Protect note: this app deliberately does NOT ship a `NotificationListenerService` (that
 * requires `BIND_NOTIFICATION_LISTENER_SERVICE`, which makes Play Protect hard-block sideloaded
 * installs on Android 14+). Router events are fed by [ShizukuNotificationMirror] instead.
 */
class NotificationMirrorRouter(
    private val ownPackageName: String,
    private val mutedPackages: MutableSet<String> = mutableSetOf()
) {
    private val replyExecutors = ConcurrentHashMap<String, ReplyActionExecutor>()

    fun mutePackage(packageName: String) {
        mutedPackages.add(packageName)
    }

    fun onPosted(
        sbnKey: String,
        packageName: String,
        appName: String,
        title: String,
        body: String,
        timestampMs: Long,
        replyExecutor: ReplyActionExecutor?
    ): NotificationEventPayload? {
        if (packageName == ownPackageName || packageName in mutedPackages) {
            return null
        }
        if (replyExecutor != null) {
            replyExecutors[sbnKey] = replyExecutor
        }
        return NotificationEventPayload(
            action = "POST",
            sbnKey = sbnKey,
            appName = appName,
            packageName = packageName,
            title = title,
            body = body,
            timestampMs = timestampMs,
            canReply = replyExecutor != null
        )
    }

    fun onRemoved(sbnKey: String, packageName: String, timestampMs: Long = System.currentTimeMillis()): NotificationEventPayload? {
        replyExecutors.remove(sbnKey)
        if (packageName == ownPackageName || packageName in mutedPackages) {
            return null
        }
        return NotificationEventPayload(
            action = "DISMISS",
            sbnKey = sbnKey,
            appName = packageName.substringAfterLast('.'),
            packageName = packageName,
            title = "",
            body = "",
            timestampMs = timestampMs,
            canReply = false
        )
    }

    fun handleDeviceCommand(command: DeviceCommandPayload): Boolean {
        if (command.command != "replyToNotification") return false
        val key = command.sbnKey ?: return false
        val text = command.replyText ?: return false
        val executor = replyExecutors[key] ?: return false
        return executor.executeReply(text)
    }
}

/** One live notification parsed out of `dumpsys notification --noredact`. */
data class ShizukuNotificationRecord(
    val key: String,
    val packageName: String,
    val title: String,
    val body: String,
    val timestampMs: Long
)

/**
 * Best-effort parser for `dumpsys notification --noredact`. Kept pure (String -> records) so the
 * filtering rules stay unit-testable and the Shizuku process plumbing stays thin.
 */
object ShizukuNotificationDumpsysParser {
    private const val FLAG_ONGOING_EVENT = 0x00000008L

    private val headerPattern = Regex("""NotificationRecord\(.*?pkg=([A-Za-z0-9_.]+).*?key=([^,)\s]+)""")
    private val flagsPattern = Regex("""\bflags=0x([0-9A-Fa-f]+)""")
    private val postTimePattern = Regex("""\bpostTime=(\d+)""")
    private val titlePattern = Regex("""android\.title=(.*)""")
    private val bodyPattern = Regex("""android\.text=(.*)""")
    private val stopMarkers = listOf(
        "notification records history:",
        "notification history",
        "notification records archive:",
        "snoozed notifications",
        "recently snoozed"
    )

    fun parse(raw: String): List<ShizukuNotificationRecord> {
        if (raw.isEmpty()) return emptyList()
        val records = LinkedHashMap<String, ShizukuNotificationRecord>()
        var packageName: String? = null
        var key: String? = null
        var flags = 0L
        var postTime = 0L
        var title = ""
        var body = ""

        fun flush() {
            val pkg = packageName
            val recordKey = key
            if (pkg != null && recordKey != null && !records.containsKey(recordKey)) {
                if ((flags and FLAG_ONGOING_EVENT) == 0L) {
                    records[recordKey] = ShizukuNotificationRecord(
                        key = recordKey,
                        packageName = pkg,
                        title = title,
                        body = body,
                        timestampMs = if (postTime > 0L) postTime else System.currentTimeMillis()
                    )
                }
            }
            packageName = null
            key = null
            flags = 0L
            postTime = 0L
            title = ""
            body = ""
        }

        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            val lowered = trimmed.lowercase()
            if (stopMarkers.any { lowered.startsWith(it) }) {
                flush()
                break
            }
            val header = headerPattern.find(line)
            if (header != null) {
                flush()
                packageName = header.groupValues[1]
                key = header.groupValues[2]
                continue
            }
            if (key == null) continue
            flagsPattern.find(line)?.let { flags = it.groupValues[1].toLongOrNull(16) ?: flags }
            postTimePattern.find(line)?.let { postTime = it.groupValues[1].toLongOrNull() ?: postTime }
            titlePattern.find(line)?.let { title = cleanExtraValue(it.groupValues[1]) }
            bodyPattern.find(line)?.let { body = cleanExtraValue(it.groupValues[1]) }
        }
        flush()
        return records.values.toList()
    }

    internal fun cleanExtraValue(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") return ""
        val open = trimmed.indexOf('(')
        val value = if (open >= 0 && trimmed.endsWith(")")) {
            trimmed.substring(open + 1, trimmed.length - 1)
        } else {
            trimmed
        }
        return value.replace("\\n", "\n").trim()
    }
}

/**
 * Play-Protect-clean notification mirroring.
 *
 * Instead of a manifest `NotificationListenerService` (which needs the simulating-sensitive
 * `BIND_NOTIFICATION_LISTENER_SERVICE` permission), this polls the live notification list with a
 * Shizuku shell process and forwards sanitized events to macOS. Requires Shizuku to be running with
 * the app granted access, both of which are requested from the app UI.
 */
object ShizukuNotificationMirror {
    private const val POLL_INTERVAL_MS = 5_000L
    private const val DUMPSYS_TIMEOUT_SECONDS = 8L
    private const val MAX_DUMPSYS_CHARS = 4 * 1024 * 1024
    private const val DUMPSYS_COMMAND = "dumpsys notification --noredact"

    private val router = NotificationMirrorRouter(ownPackageName = NotificationCompanionBridge.CORE_PACKAGE_NAME)
    private val seenPackages = ConcurrentHashMap<String, String>()
    private val appLabelCache = ConcurrentHashMap<String, String>()

    @Volatile private var pollingJob: Job? = null
    @Volatile private var lastReadyState = false

    fun isShizukuReady(): Boolean = RemoteControlExecutor.inspectStatus() == CursorControlStatus.SHIZUKU_ACTIVE

    fun start(
        scope: CoroutineScope,
        appLabelProvider: (String) -> String = { pkg -> pkg.substringAfterLast('.') }
    ) {
        if (pollingJob?.isActive == true) return
        pollingJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { pollOnce(appLabelProvider) }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        pollingJob?.cancel()
        pollingJob = null
        seenPackages.clear()
        lastReadyState = false
    }

    /**
     * Polls once, emitting `POST` for live notifications and `DISMISS` for keys that disappeared.
     * Returns the number of mirrored notifications.
     */
    internal fun pollOnce(appLabelProvider: (String) -> String = { pkg -> pkg.substringAfterLast('.') }): Int {
        if (!isShizukuReady()) {
            if (lastReadyState) {
                NotificationCompanionBridge.clearFeed()
                BridgeActivityHub.appendWireEvent("NOTIF_MIRROR_PAUSED(shizuku unavailable)")
            }
            lastReadyState = false
            seenPackages.clear()
            return 0
        }
        val raw = readDumpsysOutput() ?: return 0
        val parsed = ShizukuNotificationDumpsysParser.parse(raw)
        val currentKeys = parsed.associate { it.key to it.packageName }

        seenPackages.keys.filter { it !in currentKeys }.forEach { staleKey ->
            val pkg = seenPackages[staleKey] ?: return@forEach
            router.onRemoved(staleKey, pkg)?.let { NotificationCompanionBridge.dispatchIncomingEvent(it) }
        }
        seenPackages.clear()
        seenPackages.putAll(currentKeys)

        parsed.forEach { record ->
            val event = router.onPosted(
                sbnKey = record.key,
                packageName = record.packageName,
                appName = appLabelFor(record.packageName, appLabelProvider),
                title = record.title,
                body = record.body,
                timestampMs = record.timestampMs,
                replyExecutor = null
            ) ?: return@forEach
            NotificationCompanionBridge.dispatchIncomingEvent(event)
        }
        if (!lastReadyState) {
            lastReadyState = true
            BridgeActivityHub.appendWireEvent("NOTIF_MIRROR_ACTIVE(shizuku)")
        }
        return parsed.size
    }

    /**
     * Inline replies require binding a notification listener, which is exactly what Play Protect
     * blocks, so the Shizuku path is read-only. Returns false so the Mac surfaces an unsupported hint.
     */
    fun handleDeviceCommand(command: DeviceCommandPayload): Boolean {
        if (command.command == "dismissNotification") {
            BridgeActivityHub.appendWireEvent("NOTIF_DISMISS_UNSUPPORTED(shizuku-read-only)")
        }
        return false
    }

    private fun appLabelFor(packageName: String, appLabelProvider: (String) -> String): String {
        appLabelCache[packageName]?.let { return it }
        val label = runCatching { appLabelProvider(packageName) }
            .getOrElse { packageName.substringAfterLast('.') }
            .ifBlank { packageName.substringAfterLast('.') }
        appLabelCache[packageName] = label
        return label
    }

    private fun readDumpsysOutput(): String? {
        return runCatching {
            val newProcess = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val process = newProcess.invoke(null, arrayOf("sh", "-c", DUMPSYS_COMMAND), null, null) as Process
            val buffer = StringBuilder()
            val reader = Thread {
                runCatching {
                    process.inputStream.bufferedReader().use { stream ->
                        val chunk = CharArray(8192)
                        while (buffer.length < MAX_DUMPSYS_CHARS) {
                            val read = stream.read(chunk)
                            if (read <= 0) break
                            buffer.append(chunk, 0, read)
                        }
                    }
                }
            }.apply {
                isDaemon = true
                name = "shizuku-dumpsys-notification"
                start()
            }
            reader.join(TimeUnit.SECONDS.toMillis(DUMPSYS_TIMEOUT_SECONDS))
            val finished = !reader.isAlive
            runCatching { process.destroy() }
            if (!finished) {
                BridgeActivityHub.appendWireEvent("NOTIF_MIRROR_TIMEOUT(dumpsys)")
                return null
            }
            buffer.toString()
        }.onFailure { err ->
            BridgeActivityHub.appendWireEvent("NOTIF_MIRROR_ERR(${err.message ?: "unknown"})")
        }.getOrNull()
    }
}
