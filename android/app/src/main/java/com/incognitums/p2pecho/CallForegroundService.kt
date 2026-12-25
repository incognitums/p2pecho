package com.incognitums.p2pecho

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Dual-mode foreground service supporting:
 * 1) Silent background Standby (`FOREGROUND_SERVICE_TYPE_DATA_SYNC`, no microphone active)
 *    with a 200 ms native event poller, lock-screen full-screen incoming call wakeup,
 *    and background message/file notifications.
 * 2) Active PQ-Hybrid Voice Call (`FOREGROUND_SERVICE_TYPE_MICROPHONE`), smoothly
 *    downgrading back to Standby on hangup when listening remains enabled.
 */
class CallForegroundService : Service() {

    companion object {
        private const val STANDBY_CHANNEL_ID = "p2pecho_standby"
        private const val CALL_CHANNEL_ID = "p2pecho_call_channel"
        const val INCOMING_CALL_CHANNEL_ID = "p2pecho_incoming_call_v2"
        private const val LEGACY_INCOMING_CALL_CHANNEL_ID = "p2pecho_incoming_call"
        const val MESSAGE_CHANNEL_ID = "p2pecho_messages"
        const val MISSED_CALL_CHANNEL_ID = "p2pecho_missed_call"
        const val PAIR_REQUEST_CHANNEL_ID = "p2pecho_pair_requests"

        private const val FOREGROUND_NOTIF_ID = 3001
        const val INCOMING_CALL_NOTIF_ID = 3002
        private const val BOOT_FALLBACK_NOTIF_ID = 3004
        const val STANDBY_INCOMING_CALL_NOTIF_ID = 3005

        private fun missedCallNotifId(peerFp: String): Int =
            3200 + (peerFp.lowercase(Locale.US).hashCode() and 0x1FF)

        private fun standbyMissedCallNotifId(profileId: String, peerFp: String): Int =
            0x4000 or ((profileId + "_" + peerFp.lowercase(Locale.US)).hashCode() and 0x0FFF)

        private fun standbyMessageNotifId(profileId: String, peerFp: String, fallbackName: String): Int =
            0x5000 or ((profileId + "_" + peerFp.lowercase(Locale.US).ifEmpty { fallbackName }).hashCode() and 0x0FFF)

        private fun profileDisplayLabel(context: Context, profileId: String): String {
            val appCtx = context.applicationContext
            return ProfileStore.listProfiles(appCtx)
                .firstOrNull { it.id == profileId }
                ?.let { ProfileStore.displayLabel(it) }
                ?: profileId
        }

        private const val POLL_INTERVAL_MS = 200L

        private const val PREFS_NAME = "p2pecho_prefs"
        private const val KEY_AUTO_START_ON_BOOT = "auto_start_on_boot_v1"
        private const val KEY_STANDBY_DESIRED = "standby_desired_v1"
        private const val KEY_LAST_BOOT_COUNT_SEEN = "last_boot_count_seen_v1"
        private const val KEY_LAST_BOOT_RECEIVER_COUNT = "last_boot_receiver_count_v1"
        private const val KEY_LAST_BOOT_STATUS = "last_boot_status_v1"
        private const val KEY_OEM_AUTOSTART_CONFIRMED = "oem_autostart_confirmed_v1"

        const val ACTION_START_STANDBY = "com.incognitums.p2pecho.ACTION_START_STANDBY"
        const val ACTION_BOOT_START_STANDBY = "com.incognitums.p2pecho.ACTION_BOOT_START_STANDBY"
        const val ACTION_STOP_STANDBY = "com.incognitums.p2pecho.ACTION_STOP_STANDBY"
        const val ACTION_START_CALL = "com.incognitums.p2pecho.ACTION_START_CALL"
        const val ACTION_UPDATE_CALL = "com.incognitums.p2pecho.ACTION_UPDATE_CALL"
        const val ACTION_STOP_CALL = "com.incognitums.p2pecho.ACTION_STOP_CALL"
        const val ACTION_HANGUP = "com.incognitums.p2pecho.ACTION_HANGUP"
        const val ACTION_REJECT_INCOMING = "com.incognitums.p2pecho.ACTION_REJECT_INCOMING"
        const val ACTION_REJECT_STANDBY_INCOMING = "com.incognitums.p2pecho.ACTION_REJECT_STANDBY_INCOMING"

        const val EXTRA_PEER_NAME = "peer_name"
        const val EXTRA_SUBTITLE = "subtitle"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isPollerActive: Boolean = false
            private set

        private val ringerLock = Any()
        private var sharedRingtone: Ringtone? = null
        private var sharedVibrator: Vibrator? = null
        private var sharedFallbackTone: ToneGenerator? = null

        fun isAutoStartEnabled(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_START_ON_BOOT, true)

        fun setAutoStartEnabled(context: Context, enabled: Boolean) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTO_START_ON_BOOT, enabled)
                .apply()
        }

        fun isStandbyDesired(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_STANDBY_DESIRED, true)

        fun setStandbyDesired(context: Context, desired: Boolean) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_STANDBY_DESIRED, desired)
                .apply()
        }

        fun hasExistingIdentity(context: Context): Boolean =
            ProfileStore.hasExistingIdentity(context)

        fun getCurrentBootCount(context: Context): Int =
            try {
                Settings.Global.getInt(
                    context.applicationContext.contentResolver,
                    Settings.Global.BOOT_COUNT,
                    -1,
                )
            } catch (_: Exception) {
                -1
            }

        fun recordBootStatus(context: Context, msg: String) {
            val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_BOOT_STATUS, "[$stamp] $msg")
                .apply()
        }

        fun getLastBootStatus(context: Context): String {
            AppLang.isThai(context)
            return context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_BOOT_STATUS, null)
                ?.takeIf { it.isNotBlank() }
                ?: AppLang.tr("ยังไม่มีบันทึกการบูต", "No boot record yet")
        }

        fun markBootReceiverTriggered(context: Context) {
            val count = getCurrentBootCount(context)
            if (count >= 0) {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_LAST_BOOT_RECEIVER_COUNT, count)
                    .apply()
            }
        }

        fun wasBootAutoStartMissed(context: Context): Boolean {
            val appCtx = context.applicationContext
            if (!hasExistingIdentity(appCtx) || !isAutoStartEnabled(appCtx) || !isStandbyDesired(appCtx)) {
                return false
            }
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val currentBootCount = getCurrentBootCount(appCtx)
            val lastSeen = prefs.getInt(KEY_LAST_BOOT_COUNT_SEEN, -1)
            val lastReceiver = prefs.getInt(KEY_LAST_BOOT_RECEIVER_COUNT, -1)
            return currentBootCount > 0 &&
                lastSeen > 0 &&
                currentBootCount > lastSeen &&
                lastReceiver < currentBootCount
        }

        fun recordUiSessionBootCount(context: Context) {
            val count = getCurrentBootCount(context)
            if (count >= 0) {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_LAST_BOOT_COUNT_SEEN, count)
                    .apply()
            }
        }

        fun isOemAutostartConfirmed(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_OEM_AUTOSTART_CONFIRMED, false)

        fun setOemAutostartConfirmed(context: Context, confirmed: Boolean) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_OEM_AUTOSTART_CONFIRMED, confirmed)
                .apply()
        }

        private fun showBootFallbackNotification(context: Context) {
            try {
                val appCtx = context.applicationContext
                ensureNotificationChannels(appCtx)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    if (ContextCompat.checkSelfPermission(
                            appCtx,
                            Manifest.permission.POST_NOTIFICATIONS,
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        return
                    }
                }
                val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val pendingIntent = PendingIntent.getActivity(
                    appCtx,
                    BOOT_FALLBACK_NOTIF_ID,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val notif = NotificationCompat.Builder(appCtx, MESSAGE_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                    .setContentTitle(
                        AppLang.tr(
                            "p2pecho ยังไม่เริ่มรับสายหลังรีบูต",
                            "p2pecho standby did not start after reboot",
                        )
                    )
                    .setContentText(
                        AppLang.tr(
                            "แตะเพื่อเปิดโหมดพร้อมรับสาย และตั้งค่าเปิดใช้งานอัตโนมัติ",
                            "Tap to enable standby and configure auto-start",
                        )
                    )
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setContentIntent(pendingIntent)
                    .build()
                NotificationManagerCompat.from(appCtx).notify(BOOT_FALLBACK_NOTIF_ID, notif)
            } catch (_: Exception) {
            }
        }

        fun startStandby(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, CallForegroundService::class.java).apply {
                action = ACTION_START_STANDBY
            }
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (_: Exception) {
            }
        }

        fun refreshStandbyNotification(context: Context) {
            val appCtx = context.applicationContext
            if (!isRunning || TalkEngineManager.inCall) return
            val intent = Intent(appCtx, CallForegroundService::class.java).apply {
                action = ACTION_START_STANDBY
            }
            try {
                appCtx.startService(intent)
            } catch (_: Exception) {
                try {
                    ContextCompat.startForegroundService(appCtx, intent)
                } catch (_: Exception) {
                }
            }
        }

        fun startStandbyFromBoot(context: Context): Boolean {
            val appCtx = context.applicationContext
            AppLang.init(appCtx)
            DebugLogStore.init(appCtx)
            markBootReceiverTriggered(appCtx)
            val hasId = hasExistingIdentity(appCtx)
            val autoStart = isAutoStartEnabled(appCtx)
            val standbyDesired = isStandbyDesired(appCtx)
            if (!hasId || !autoStart || !standbyDesired) {
                val reason = AppLang.tr(
                    "ข้าม auto-start (identity=$hasId, autoStart=$autoStart, standby=$standbyDesired)",
                    "Skipped auto-start (identity=$hasId, autoStart=$autoStart, standby=$standbyDesired)",
                )
                DebugLogStore.log(
                    "BOOT",
                    "Skipped auto-start (hasIdentity=$hasId, autoStart=$autoStart, standbyDesired=$standbyDesired)",
                )
                recordBootStatus(appCtx, reason)
                return false
            }
            if (ProfileStore.isActiveProfilePassphraseProtected(appCtx)) {
                recordBootStatus(appCtx, "Active profile requires passphrase — open app to unlock")
                DebugLogStore.log("BOOT", "Active profile requires passphrase — skipped auto-start")
                showBootFallbackNotification(appCtx)
                return false
            }
            val intent = Intent(appCtx, CallForegroundService::class.java).apply {
                action = ACTION_BOOT_START_STANDBY
            }
            return try {
                ContextCompat.startForegroundService(appCtx, intent)
                DebugLogStore.log("BOOT", "Dispatched ACTION_BOOT_START_STANDBY")
                recordBootStatus(appCtx, AppLang.tr("ปลุก Standby หลังบูตสำเร็จ", "Standby started after boot"))
                true
            } catch (e: Exception) {
                val errSummary = "${e.javaClass.simpleName}: ${e.message}"
                DebugLogStore.log(
                    "BOOT",
                    "Failed to start foreground service on boot: $errSummary",
                )
                recordBootStatus(
                    appCtx,
                    AppLang.tr(
                        "ระบบบล็อก FGS หลังบูต ($errSummary)",
                        "OS blocked FGS on boot ($errSummary)",
                    ),
                )
                showBootFallbackNotification(appCtx)
                false
            }
        }

        fun stopStandby(context: Context) {
            val appCtx = context.applicationContext
            if (!isRunning) return
            val intent = Intent(appCtx, CallForegroundService::class.java).apply {
                action = ACTION_STOP_STANDBY
            }
            try {
                appCtx.startService(intent)
            } catch (_: Exception) {
                try {
                    appCtx.stopService(Intent(appCtx, CallForegroundService::class.java))
                } catch (_: Exception) {
                }
            }
        }

        fun startCall(context: Context, peerName: String, subtitle: String) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, CallForegroundService::class.java).apply {
                action = ACTION_START_CALL
                putExtra(EXTRA_PEER_NAME, peerName)
                putExtra(EXTRA_SUBTITLE, subtitle)
            }
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (_: Exception) {
            }
        }

        fun updateCall(context: Context, peerName: String, subtitle: String) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, CallForegroundService::class.java).apply {
                action = ACTION_UPDATE_CALL
                putExtra(EXTRA_PEER_NAME, peerName)
                putExtra(EXTRA_SUBTITLE, subtitle)
            }
            try {
                appCtx.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun stopCall(context: Context) {
            val appCtx = context.applicationContext
            if (!isRunning) return
            val intent = Intent(appCtx, CallForegroundService::class.java).apply {
                action = ACTION_STOP_CALL
            }
            try {
                appCtx.startService(intent)
            } catch (_: Exception) {
                if (!TalkEngineManager.isListening) {
                    try {
                        appCtx.stopService(Intent(appCtx, CallForegroundService::class.java))
                    } catch (_: Exception) {
                    }
                }
            }
        }

        fun ensureNotificationChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val appCtx = context.applicationContext
            val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return

            // 1) Silent Standby Channel
            val standbyChannel = NotificationChannel(
                STANDBY_CHANNEL_ID,
                "p2pecho Background Standby",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = AppLang.tr(
                    "โหมดรอรับสายและข้อความเข้ารหัส PQ-Hybrid เบื้องหลังแบบเงียบ",
                    "Silent background standby for PQ-Hybrid calls and messages",
                )
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(standbyChannel)

            // 2) Active Voice Call Channel
            val callChannel = NotificationChannel(
                CALL_CHANNEL_ID,
                "p2pecho Active Voice Call",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Keeps encrypted PQ-Hybrid voice calls active in the background"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(callChannel)

            // 3) High-Priority Incoming Call Channel (Lock-screen wakeup, silent: CallSoundController owns audio/vibration)
            try {
                nm.deleteNotificationChannel(LEGACY_INCOMING_CALL_CHANNEL_ID)
            } catch (_: Exception) {
            }
            val incomingChannel = NotificationChannel(
                INCOMING_CALL_CHANNEL_ID,
                "p2pecho Incoming Calls",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = AppLang.tr(
                    "แจ้งเตือนสายเรียกเข้าแบบเต็มหน้าจอแม้ล็อกจออยู่",
                    "Full-screen incoming call alerts even on the lock screen",
                )
                setShowBadge(true)
                enableVibration(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(incomingChannel)

            // 4) Direct Messages & Files Channel
            val msgChannel = NotificationChannel(
                MESSAGE_CHANNEL_ID,
                "p2pecho Direct Messages & Files",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = AppLang.tr(
                    "แจ้งเตือนข้อความและไฟล์เข้ารหัส PQ-Hybrid 1:1 ที่ส่งเข้ามาใหม่",
                    "Alerts for new encrypted 1:1 PQ-Hybrid messages and files",
                )
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 220, 120, 220)
                setShowBadge(true)
            }
            nm.createNotificationChannel(msgChannel)

            // 5) Missed Call Channel
            val missedCallChannel = NotificationChannel(
                MISSED_CALL_CHANNEL_ID,
                AppLang.tr("สายที่ไม่ได้รับ", "Missed Calls"),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = AppLang.tr(
                    "แจ้งเตือนเมื่อมีสายเรียกเข้าหรือสายซ้อนที่ไม่ได้รับ",
                    "Notifications for missed incoming or call-waiting calls",
                )
                setShowBadge(true)
            }
            nm.createNotificationChannel(missedCallChannel)

            // 6) One-Way Pair Requests Channel
            val pairReqChannel = NotificationChannel(
                PAIR_REQUEST_CHANNEL_ID,
                AppLang.tr("คำขอจับคู่เพื่อน", "Pair Requests"),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = AppLang.tr(
                    "แจ้งเตือนเมื่อมีคำขอจับคู่ 1 ทางใหม่ หรือเพื่อนตอบรับคำขอ",
                    "Notifications for incoming one-way pair requests and acceptances",
                )
                setShowBadge(true)
            }
            nm.createNotificationChannel(pairReqChannel)
        }

        fun showPairRequestNotification(
            context: Context,
            peerName: String,
            peerFingerprint: String,
            sas: String,
            note: String,
        ) {
            val appCtx = context.applicationContext
            if (PeerPrefs.isPeerBlocked(appCtx, peerFingerprint) ||
                PeerPrefs.isPeerMuted(appCtx, peerFingerprint)
            ) {
                return
            }
            ensureNotificationChannels(appCtx)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        appCtx,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    return
                }
            }
            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val notifId = 0x6000 or (peerFingerprint.lowercase(Locale.US).hashCode() and 0x0FFF)
            val pi = PendingIntent.getActivity(
                appCtx,
                notifId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notePart = if (note.isNotBlank()) " · ${note.take(40)}" else ""
            val body = AppLang.tr(
                "รหัส SAS: $sas$notePart",
                "SAS: $sas$notePart",
            )
            val notif = NotificationCompat.Builder(appCtx, PAIR_REQUEST_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(
                    AppLang.tr("📨 คำขอจับคู่จาก $peerName", "📨 Pair request from $peerName")
                )
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            try {
                NotificationManagerCompat.from(appCtx).notify(notifId, notif)
            } catch (_: SecurityException) {
            }
        }

        fun showPairAcceptedNotification(
            context: Context,
            peerName: String,
            peerFingerprint: String,
        ) {
            val appCtx = context.applicationContext
            if (PeerPrefs.isPeerBlocked(appCtx, peerFingerprint)) return
            ensureNotificationChannels(appCtx)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        appCtx,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    return
                }
            }
            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val notifId = 0x6800 or (peerFingerprint.lowercase(Locale.US).hashCode() and 0x07FF)
            val pi = PendingIntent.getActivity(
                appCtx,
                notifId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = NotificationCompat.Builder(appCtx, PAIR_REQUEST_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(
                    AppLang.tr("✅ $peerName ยอมรับคำขอจับคู่แล้ว", "✅ $peerName accepted your pair request")
                )
                .setContentText(
                    AppLang.tr("พร้อมโทรและแชทแบบเข้ารหัส PQ-Hybrid", "Ready for PQ-Hybrid calls and chat")
                )
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            try {
                NotificationManagerCompat.from(appCtx).notify(notifId, notif)
            } catch (_: SecurityException) {
            }
        }

        fun startIncomingAlert(context: Context, profileId: String? = null) {
            CallSoundController.startIncomingAlert(context.applicationContext, profileId)
        }

        fun stopIncomingAlert() {
            CallSoundController.stopIncomingAlert()
        }

        fun dismissIncomingCallAlert(context: Context) {
            stopIncomingAlert()
            try {
                NotificationManagerCompat.from(context.applicationContext)
                    .cancel(INCOMING_CALL_NOTIF_ID)
            } catch (_: Exception) {
            }
        }

        fun handleBackgroundCallWaiting(
            context: Context,
            callerName: String,
            fingerprint: String,
        ) {
            val appCtx = context.applicationContext
            if (PeerPrefs.isPeerBlocked(appCtx, fingerprint)) return
            try {
                val tg = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 75)
                tg.startTone(ToneGenerator.TONE_SUP_CALL_WAITING, 350)
            } catch (_: Exception) {
            }
            if (TalkEngineManager.inCall && isRunning) {
                val activePeer = TalkEngineManager.activePeerName ?: "Peer"
                updateCall(
                    appCtx,
                    activePeer,
                    AppLang.tr("📞 สายซ้อนจาก $callerName", "📞 Call waiting from $callerName"),
                )
            }
        }

        fun dismissCallWaitingAlert(context: Context) {
            val appCtx = context.applicationContext
            if (TalkEngineManager.inCall && isRunning) {
                val activePeer = TalkEngineManager.activePeerName ?: "Peer"
                updateCall(appCtx, activePeer, "🔒 X25519+ML-KEM-768 · Active Call")
            }
        }

        fun isDeviceLockedOrScreenOff(context: Context): Boolean {
            val appCtx = context.applicationContext
            val km = appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            if (km?.isKeyguardLocked == true) return true
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isInteractive) return true
            return false
        }

        private fun buildIncomingCallIntent(
            context: Context,
            callerName: String,
            fingerprint: String,
        ): Intent {
            val appCtx = context.applicationContext
            val targetCls = if (isDeviceLockedOrScreenOff(appCtx)) {
                IncomingCallActivity::class.java
            } else {
                MainActivity::class.java
            }
            return Intent(appCtx, targetCls).apply {
                action = MainActivity.ACTION_SHOW_INCOMING
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_NO_USER_ACTION
                putExtra(MainActivity.EXTRA_INCOMING_CALL, true)
                putExtra(MainActivity.EXTRA_INCOMING_CALLER, callerName)
                putExtra(MainActivity.EXTRA_INCOMING_FP, fingerprint)
            }
        }

        fun handleBackgroundIncomingCall(
            context: Context,
            callerName: String,
            fingerprint: String,
        ) {
            val appCtx = context.applicationContext
            if (PeerPrefs.isPeerBlocked(appCtx, fingerprint)) return
            ensureNotificationChannels(appCtx)
            startIncomingAlert(appCtx, TalkEngineManager.activeProfileId)

            val fullScreenIntent = buildIncomingCallIntent(appCtx, callerName, fingerprint)
            val canNotify = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    appCtx,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }

            if (canNotify) {
                val fullScreenPending = PendingIntent.getActivity(
                    appCtx,
                    201,
                    fullScreenIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )

                val acceptIntent = buildIncomingCallIntent(appCtx, callerName, fingerprint).apply {
                    action = MainActivity.ACTION_ACCEPT_INCOMING
                    putExtra(MainActivity.EXTRA_AUTO_ACCEPT, true)
                }
                val acceptPending = PendingIntent.getActivity(
                    appCtx,
                    203,
                    acceptIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )

                val rejectIntent = Intent(appCtx, CallForegroundService::class.java).apply {
                    action = ACTION_REJECT_INCOMING
                }
                val rejectPending = PendingIntent.getService(
                    appCtx,
                    202,
                    rejectIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )

                val notification = NotificationCompat.Builder(appCtx, INCOMING_CALL_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                    .setContentTitle(
                        AppLang.tr("📞 สายเรียกเข้า · $callerName", "📞 Incoming call · $callerName")
                    )
                    .setContentText(
                        AppLang.tr(
                            "สายสนทนาเข้ารหัส PQ-Hybrid 1:1",
                            "Encrypted 1:1 PQ-Hybrid voice call",
                        )
                    )
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setOngoing(true)
                    .setAutoCancel(false)
                    .setContentIntent(fullScreenPending)
                    .setFullScreenIntent(fullScreenPending, true)
                    .addAction(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        AppLang.tr("ปฏิเสธ", "Decline"),
                        rejectPending,
                    )
                    .addAction(
                        android.R.drawable.ic_menu_call,
                        AppLang.tr("รับสาย", "Answer"),
                        acceptPending,
                    )
                    .build()

                try {
                    NotificationManagerCompat.from(appCtx).notify(INCOMING_CALL_NOTIF_ID, notification)
                } catch (_: SecurityException) {
                }
            }

            try {
                appCtx.startActivity(fullScreenIntent)
            } catch (_: Exception) {
            }
        }

        fun handleBackgroundDirectMessage(
            context: Context,
            peerFingerprint: String,
            displayPeerName: String,
            bodyText: String,
        ) {
            val appCtx = context.applicationContext
            if (PeerPrefs.isPeerBlocked(appCtx, peerFingerprint) ||
                PeerPrefs.isPeerMuted(appCtx, peerFingerprint)
            ) {
                return
            }
            ensureNotificationChannels(appCtx)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        appCtx,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    return
                }
            }

            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_CHAT_PEER_FP, peerFingerprint)
                putExtra(MainActivity.EXTRA_OPEN_CHAT_PEER_NAME, displayPeerName)
            }
            val reqCode = (peerFingerprint.ifEmpty { displayPeerName }.hashCode() and 0x7FFFFFFF)
            val pendingIntent = PendingIntent.getActivity(
                appCtx,
                reqCode,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val notif = NotificationCompat.Builder(appCtx, MESSAGE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("💬 $displayPeerName")
                .setContentText(bodyText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            try {
                val notifId = peerFingerprint.lowercase(Locale.US).ifEmpty { displayPeerName }.hashCode()
                NotificationManagerCompat.from(appCtx).notify(notifId, notif)
            } catch (_: SecurityException) {
            }
        }

        fun dismissMissedCallNotification(context: Context, peerFp: String) {
            val cleanFp = peerFp.trim()
            if (cleanFp.isEmpty()) return
            try {
                NotificationManagerCompat.from(context.applicationContext)
                    .cancel(missedCallNotifId(cleanFp))
            } catch (_: Exception) {
            }
        }

        fun showMissedCallNotification(
            context: Context,
            callerName: String,
            peerFp: String,
        ) {
            val appCtx = context.applicationContext
            val resolvedName = callerName.trim().ifBlank { AppLang.tr("คู่สาย", "Peer") }
            val cleanFp = peerFp.trim()
            MissedCallStore.recordMissedCall(appCtx, cleanFp, resolvedName)
            TalkEngineManager.notifyMissedCallRecorded()

            ensureNotificationChannels(appCtx)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        appCtx,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    return
                }
            }
            val timeStr = SimpleDateFormat("HH:mm", Locale.US).format(Date())
            val title = AppLang.tr(
                "📞 สายที่ไม่ได้รับจาก $resolvedName",
                "📞 Missed call from $resolvedName",
            )
            val body = AppLang.tr(
                "แตะเพื่อเปิดแชท หรือกดโทรกลับได้ทันที · $timeStr",
                "Tap to open chat or call back · $timeStr",
            )

            val openChatIntent = Intent(appCtx, MainActivity::class.java).apply {
                action = MainActivity.ACTION_OPEN_CHAT
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_CHAT_PEER_FP, cleanFp)
                putExtra(MainActivity.EXTRA_OPEN_CHAT_PEER_NAME, resolvedName)
            }
            val baseReqCode = missedCallNotifId(cleanFp)
            val contentPending = PendingIntent.getActivity(
                appCtx,
                baseReqCode + 10_000,
                openChatIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val callbackIntent = Intent(appCtx, MainActivity::class.java).apply {
                action = MainActivity.ACTION_CALLBACK_PEER
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_CHAT_PEER_FP, cleanFp)
                putExtra(MainActivity.EXTRA_OPEN_CHAT_PEER_NAME, resolvedName)
            }
            val callbackPending = PendingIntent.getActivity(
                appCtx,
                baseReqCode + 20_000,
                callbackIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val notif = NotificationCompat.Builder(appCtx, MISSED_CALL_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
                .setAutoCancel(true)
                .setContentIntent(contentPending)
                .addAction(
                    android.R.drawable.sym_action_call,
                    AppLang.tr("📞 โทรกลับ", "📞 Call Back"),
                    callbackPending,
                )
                .addAction(
                    android.R.drawable.stat_notify_chat,
                    AppLang.tr("💬 แชท", "💬 Message"),
                    contentPending,
                )
                .build()

            try {
                NotificationManagerCompat.from(appCtx).notify(baseReqCode, notif)
            } catch (_: SecurityException) {
            }
        }

        fun dismissStandbyIncomingCallAlert(context: Context) {
            val appCtx = context.applicationContext
            try {
                NotificationManagerCompat.from(appCtx)
                    .cancel(STANDBY_INCOMING_CALL_NOTIF_ID)
            } catch (_: Exception) {
            }
            if (TalkEngineManager.pendingIncomingCaller.isNullOrBlank() &&
                TalkEngineManager.pendingIncomingFingerprint.isNullOrBlank()
            ) {
                stopIncomingAlert()
            }
        }

        fun handleStandbyIncomingCall(
            context: Context,
            profileId: String,
            callerName: String,
            fingerprint: String,
        ) {
            val appCtx = context.applicationContext
            if (PeerPrefs.isPeerBlocked(appCtx, fingerprint, profileId)) return
            ensureNotificationChannels(appCtx)
            startIncomingAlert(appCtx, profileId)

            val profileLabel = profileDisplayLabel(appCtx, profileId)
            val openBannerIntent = Intent(appCtx, MainActivity::class.java).apply {
                action = MainActivity.ACTION_SHOW_INCOMING
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_TARGET_PROFILE_ID, profileId)
                putExtra(MainActivity.EXTRA_INCOMING_CALLER, callerName)
                putExtra(MainActivity.EXTRA_INCOMING_FP, fingerprint)
            }

            val canNotify = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    appCtx,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
            if (!canNotify) return

            val contentPending = PendingIntent.getActivity(
                appCtx,
                206,
                openBannerIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val acceptIntent = Intent(appCtx, MainActivity::class.java).apply {
                action = MainActivity.ACTION_SWITCH_ACCEPT_STANDBY
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_TARGET_PROFILE_ID, profileId)
                putExtra(MainActivity.EXTRA_INCOMING_CALLER, callerName)
                putExtra(MainActivity.EXTRA_INCOMING_FP, fingerprint)
            }
            val acceptPending = PendingIntent.getActivity(
                appCtx,
                205,
                acceptIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val rejectIntent = Intent(appCtx, CallForegroundService::class.java).apply {
                action = ACTION_REJECT_STANDBY_INCOMING
            }
            val rejectPending = PendingIntent.getService(
                appCtx,
                204,
                rejectIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val notif = NotificationCompat.Builder(appCtx, INCOMING_CALL_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setContentTitle(
                    AppLang.tr(
                        "[$profileLabel] 📞 สายเรียกเข้า · $callerName",
                        "[$profileLabel] 📞 Incoming call · $callerName",
                    )
                )
                .setContentText(
                    AppLang.tr(
                        "แตะเพื่อสลับโปรไฟล์หรือกดรับสายด้านล่าง",
                        "Tap to open or use Switch & Answer below",
                    )
                )
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setContentIntent(contentPending)
                .setFullScreenIntent(contentPending, true)
                .addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    AppLang.tr("ปฏิเสธ", "Decline"),
                    rejectPending,
                )
                .addAction(
                    android.R.drawable.ic_menu_call,
                    AppLang.tr("📞 สลับและรับสาย", "📞 Switch & Answer"),
                    acceptPending,
                )
                .build()

            try {
                NotificationManagerCompat.from(appCtx).notify(STANDBY_INCOMING_CALL_NOTIF_ID, notif)
            } catch (_: SecurityException) {
            }
        }

        fun handleStandbyDirectMessage(
            context: Context,
            profileId: String,
            peerFingerprint: String,
            displayPeerName: String,
            bodyText: String,
        ) {
            val appCtx = context.applicationContext
            if (PeerPrefs.isPeerBlocked(appCtx, peerFingerprint, profileId) ||
                PeerPrefs.isPeerMuted(appCtx, peerFingerprint, profileId)
            ) {
                return
            }
            ensureNotificationChannels(appCtx)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        appCtx,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    return
                }
            }
            val profileLabel = profileDisplayLabel(appCtx, profileId)
            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                action = MainActivity.ACTION_SWITCH_TO_PROFILE
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_TARGET_PROFILE_ID, profileId)
                putExtra(MainActivity.EXTRA_OPEN_CHAT_PEER_FP, peerFingerprint)
                putExtra(MainActivity.EXTRA_OPEN_CHAT_PEER_NAME, displayPeerName)
            }
            val notifId = standbyMessageNotifId(profileId, peerFingerprint, displayPeerName)
            val pendingIntent = PendingIntent.getActivity(
                appCtx,
                notifId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = NotificationCompat.Builder(appCtx, MESSAGE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("💬 [$profileLabel] $displayPeerName")
                .setContentText(bodyText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            try {
                NotificationManagerCompat.from(appCtx).notify(notifId, notif)
            } catch (_: SecurityException) {
            }
        }

        fun showStandbyMissedCallNotification(
            context: Context,
            profileId: String,
            callerName: String,
            peerFp: String,
        ) {
            val appCtx = context.applicationContext
            val resolvedName = callerName.trim().ifBlank { AppLang.tr("คู่สาย", "Peer") }
            val cleanFp = peerFp.trim()
            ensureNotificationChannels(appCtx)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        appCtx,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    return
                }
            }
            val profileLabel = profileDisplayLabel(appCtx, profileId)
            val timeStr = SimpleDateFormat("HH:mm", Locale.US).format(Date())
            val title = AppLang.tr(
                "[$profileLabel] 📞 สายที่ไม่ได้รับจาก $resolvedName",
                "[$profileLabel] 📞 Missed call from $resolvedName",
            )
            val body = AppLang.tr(
                "แตะเพื่อสลับโปรไฟล์และเปิดแชท · $timeStr",
                "Tap to switch profile and open chat · $timeStr",
            )
            val openChatIntent = Intent(appCtx, MainActivity::class.java).apply {
                action = MainActivity.ACTION_SWITCH_TO_PROFILE
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_TARGET_PROFILE_ID, profileId)
                putExtra(MainActivity.EXTRA_OPEN_CHAT_PEER_FP, cleanFp)
                putExtra(MainActivity.EXTRA_OPEN_CHAT_PEER_NAME, resolvedName)
            }
            val notifId = standbyMissedCallNotifId(profileId, cleanFp.ifEmpty { resolvedName })
            val pendingIntent = PendingIntent.getActivity(
                appCtx,
                notifId,
                openChatIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = NotificationCompat.Builder(appCtx, MISSED_CALL_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            try {
                NotificationManagerCompat.from(appCtx).notify(notifId, notif)
            } catch (_: SecurityException) {
            }
        }
    }

    private var callWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var pollScheduler: ScheduledExecutorService? = null
    private var pollTask: ScheduledFuture<*>? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        AppLang.init(applicationContext)
        ensureNotificationChannels(applicationContext)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        callWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "p2pecho:call_wakelock").apply {
            setReferenceCounted(false)
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(wifiMode, "p2pecho:standby_call_wifilock").apply {
            setReferenceCounted(false)
        }

        pollScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "p2pecho-event-poller").apply { isDaemon = true }
        }

        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        DebugLogStore.log("NET", "OS network available ($network)")
                        if (
                            !TalkEngineManager.isListening &&
                            isStandbyDesired(applicationContext) &&
                            hasExistingIdentity(applicationContext)
                        ) {
                            ensureEngineListeningOnRestart()
                        }
                        TalkEngineManager.notifyNetworkChangeAsync(pollScheduler)
                        scheduleOutboxFlushAfterNetworkRecovery()
                    }

                    override fun onLost(network: Network) {
                        DebugLogStore.log("NET", "OS network lost ($network)")
                        TalkEngineManager.notifyNetworkChangeAsync(pollScheduler)
                    }
                }
                cm.registerDefaultNetworkCallback(cb)
                connectivityManager = cm
                networkCallback = cb
            }
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action

        when (action) {
            ACTION_HANGUP -> {
                dismissIncomingCallAlert(applicationContext)
                TalkEngineManager.hangupActiveCall(applicationContext)
                TalkEngineManager.notifyLockScreenCallEnded()
                return if (TalkEngineManager.hasAnyActiveListener()) {
                    enterStandbyMode()
                } else {
                    shutdownServiceCompletely()
                }
            }

            ACTION_REJECT_INCOMING -> {
                TalkEngineManager.markLocalRejectInitiated()
                dismissIncomingCallAlert(applicationContext)
                TalkEngineManager.pendingIncomingCaller = null
                TalkEngineManager.pendingIncomingFingerprint = null
                val handle = TalkEngineManager.engineHandle
                if (handle != 0L) {
                    pollScheduler?.execute {
                        try {
                            NativeTalkBridge.nativeRejectIncoming(handle, "declined")
                        } catch (_: Exception) {
                        }
                    }
                }
                TalkEngineManager.onExternalHangupCallback?.invoke()
                TalkEngineManager.notifyLockScreenCallEnded()
                return if (TalkEngineManager.inCall) {
                    START_STICKY
                } else if (TalkEngineManager.hasAnyActiveListener()) {
                    enterStandbyMode()
                } else {
                    shutdownServiceCompletely()
                }
            }

            ACTION_REJECT_STANDBY_INCOMING -> {
                TalkEngineManager.rejectStandbyIncomingCall(applicationContext)
                return START_STICKY
            }

            ACTION_STOP_STANDBY -> {
                if (TalkEngineManager.inCall) {
                    return START_STICKY
                }
                return if (TalkEngineManager.hasAnyActiveListener()) {
                    enterStandbyMode()
                } else {
                    shutdownServiceCompletely()
                }
            }

            ACTION_STOP_CALL -> {
                dismissIncomingCallAlert(applicationContext)
                return if (TalkEngineManager.hasAnyActiveListener()) {
                    enterStandbyMode()
                } else {
                    shutdownServiceCompletely()
                }
            }

            ACTION_START_CALL, ACTION_UPDATE_CALL -> {
                dismissIncomingCallAlert(applicationContext)
                val peerName = intent.getStringExtra(EXTRA_PEER_NAME)
                    ?.takeIf { it.isNotBlank() }
                    ?: TalkEngineManager.activePeerName
                    ?: "Peer"
                val subtitle = intent.getStringExtra(EXTRA_SUBTITLE)
                    ?.takeIf { it.isNotBlank() }
                    ?: "X25519 + ML-KEM-768 · Voice & Chat"
                return enterActiveCallMode(peerName, subtitle)
            }

            ACTION_START_STANDBY -> {
                if (TalkEngineManager.inCall) {
                    val peerName = TalkEngineManager.activePeerName ?: "Peer"
                    return enterActiveCallMode(peerName, "🔒 X25519+ML-KEM-768 · Active Call")
                }
                if (isStandbyDesired(applicationContext) &&
                    (TalkEngineManager.engineHandle == 0L || !TalkEngineManager.isListening)
                ) {
                    ensureEngineListeningOnRestart()
                }
                return enterStandbyMode()
            }

            ACTION_BOOT_START_STANDBY -> {
                if (TalkEngineManager.inCall) {
                    val peerName = TalkEngineManager.activePeerName ?: "Peer"
                    return enterActiveCallMode(peerName, "🔒 X25519+ML-KEM-768 · Active Call")
                }
                if (TalkEngineManager.engineHandle == 0L || !TalkEngineManager.isListening) {
                    ensureEngineListeningOnRestart()
                }
                return enterStandbyMode()
            }

            else -> {
                // OS restarted service via START_STICKY with null intent
                ensureEngineListeningOnRestart()
                return enterStandbyMode()
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        when {
            TalkEngineManager.inCall || TalkEngineManager.isDialing -> {
                TalkEngineManager.hangupActiveCall(applicationContext)
                dismissIncomingCallAlert(applicationContext)
                if (TalkEngineManager.hasAnyActiveListener()) {
                    enterStandbyMode()
                }
            }
            !TalkEngineManager.pendingIncomingCaller.isNullOrBlank() -> {
                TalkEngineManager.markLocalRejectInitiated()
                dismissIncomingCallAlert(applicationContext)
                TalkEngineManager.pendingIncomingCaller = null
                TalkEngineManager.pendingIncomingFingerprint = null
                TalkEngineManager.notifyLockScreenCallEnded()
                val handle = TalkEngineManager.engineHandle
                if (handle != 0L) {
                    try {
                        NativeTalkBridge.nativeRejectIncoming(handle, "declined")
                    } catch (_: Exception) {
                    }
                }
                if (TalkEngineManager.hasAnyActiveListener()) {
                    enterStandbyMode()
                }
            }
        }
    }

    override fun onDestroy() {
        try {
            val cb = networkCallback
            if (cb != null) {
                connectivityManager?.unregisterNetworkCallback(cb)
            }
        } catch (_: Exception) {
        }
        networkCallback = null
        connectivityManager = null
        stopEventPoller()
        dismissIncomingCallAlert(applicationContext)
        releaseCallWakeLock()
        releaseWifiLock()
        stopForegroundCompat()
        try {
            pollScheduler?.shutdownNow()
        } catch (_: Exception) {
        }
        pollScheduler = null
        isRunning = false
        isPollerActive = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun enterStandbyMode(): Int {
        releaseCallWakeLock()
        acquireWifiLock()

        val notification = buildStandbyNotification()
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        } else {
            0
        }
        ServiceCompat.startForeground(this, FOREGROUND_NOTIF_ID, notification, serviceType)
        startEventPollerIfNeeded()
        return START_STICKY
    }

    private fun enterActiveCallMode(peerName: String, subtitle: String): Int {
        acquireCallWakeLock()
        acquireWifiLock()

        val notification = buildCallNotification(peerName, subtitle)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        ServiceCompat.startForeground(this, FOREGROUND_NOTIF_ID, notification, serviceType)
        startEventPollerIfNeeded()
        return START_STICKY
    }

    private fun shutdownServiceCompletely(): Int {
        stopEventPoller()
        dismissIncomingCallAlert(applicationContext)
        dismissStandbyIncomingCallAlert(applicationContext)
        TalkEngineManager.stopStandbyWatch(applicationContext, syncService = false)
        releaseCallWakeLock()
        releaseWifiLock()
        stopForegroundCompat()
        stopSelf()
        return START_NOT_STICKY
    }

    private fun ensureEngineListeningOnRestart() {
        val scheduler = pollScheduler ?: return
        scheduler.execute {
            if (!hasExistingIdentity(applicationContext)) return@execute
            if (ProfileStore.isActiveProfilePassphraseProtected(applicationContext) &&
                TalkEngineManager.engineHandle == 0L
            ) {
                recordBootStatus(applicationContext, "Active profile requires passphrase — open app to unlock")
                DebugLogStore.log("BOOT", "Active profile requires passphrase — stopping standby service")
                showBootFallbackNotification(applicationContext)
                stopSelf()
                return@execute
            }
            val initRes = TalkEngineManager.ensureInitialized(applicationContext)
            if (initRes.isFailure) {
                val msg = initRes.exceptionOrNull()?.message ?: "unknown init error"
                DebugLogStore.log("BOOT", "ensureInitialized failed on restart: $msg")
                recordBootStatus(
                    applicationContext,
                    AppLang.tr(
                        "เริ่มต้น engine หลังรีบูตไม่สำเร็จ: $msg",
                        "Failed to initialize engine after reboot: $msg",
                    ),
                )
                return@execute
            }
            val handle = TalkEngineManager.engineHandle
            if (handle != 0L && !TalkEngineManager.isListening) {
                val listenRes = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativeStartListen(handle)
                )
                when (listenRes) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        TalkEngineManager.isListening = true
                        DebugLogStore.log("BOOT", "Standby listener active after restart")
                        recordBootStatus(
                            applicationContext,
                            AppLang.tr(
                                "พร้อมรับสายอัตโนมัติ (Listener ทำงานแล้ว)",
                                "Auto-standby ready (listener active)",
                            ),
                        )
                        TalkEngineManager.notifyNetworkChangeAsync(scheduler)
                        for (delayMs in longArrayOf(5_000L, 15_000L)) {
                            try {
                                scheduler.schedule(
                                    { TalkEngineManager.notifyNetworkChangeAsync(scheduler) },
                                    delayMs,
                                    TimeUnit.MILLISECONDS,
                                )
                            } catch (_: Exception) {
                            }
                        }
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        DebugLogStore.log("BOOT", "nativeStartListen failed on restart: ${listenRes.error}")
                        recordBootStatus(
                            applicationContext,
                            AppLang.tr(
                                "เปิด Listener หลังรีบูตไม่สำเร็จ: ${listenRes.error}",
                                "Failed to start listener after reboot: ${listenRes.error}",
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun scheduleOutboxFlushAfterNetworkRecovery() {
        val scheduler = pollScheduler ?: return
        try {
            scheduler.schedule(
                { flushAllOutboxesQuietly() },
                1500L,
                TimeUnit.MILLISECONDS,
            )
        } catch (_: Exception) {
        }
    }

    private fun flushAllOutboxesQuietly() {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        try {
            val contactsRes = NativeTalkBridge.parseArrayEnvelope(
                NativeTalkBridge.nativeListContactsJson(handle)
            )
            if (contactsRes !is NativeTalkBridge.JniResult.Ok) return
            val arr = contactsRes.data
            var totalSent = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                if (name.isEmpty()) continue
                val flushRes = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativeFlushOutbox(handle, name)
                )
                if (flushRes is NativeTalkBridge.JniResult.Ok) {
                    totalSent += flushRes.data.optInt("sent", 0)
                }
            }
            if (totalSent > 0) {
                DebugLogStore.log("OUTBOX", "Auto-flushed $totalSent queued message(s)")
            }
        } catch (_: Exception) {
        }
    }

    private fun startEventPollerIfNeeded() {
        val scheduler = pollScheduler ?: return
        if (pollTask != null && pollTask?.isCancelled == false && pollTask?.isDone == false) {
            isPollerActive = true
            return
        }
        isPollerActive = true
        pollTask = scheduler.scheduleWithFixedDelay(
            {
                try {
                    if (TalkEngineManager.engineHandle != 0L || TalkEngineManager.standbyEngineHandle != 0L) {
                        TalkEngineManager.pollAndDispatchEvents(applicationContext)
                    }
                } catch (_: Exception) {
                }
            },
            0L,
            POLL_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun stopEventPoller() {
        isPollerActive = false
        try {
            pollTask?.cancel(false)
        } catch (_: Exception) {
        }
        pollTask = null
    }

    private fun acquireCallWakeLock() {
        try {
            if (callWakeLock?.isHeld == false) {
                callWakeLock?.acquire(4 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseCallWakeLock() {
        try {
            if (callWakeLock?.isHeld == true) {
                callWakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun acquireWifiLock() {
        try {
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWifiLock() {
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun stopForegroundCompat() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
    }

    private fun buildStandbyNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this,
            100,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val activeMeta = ProfileStore.getActiveProfile(this)
        val sProfileId = TalkEngineManager.standbyProfileId
        val standbyMeta = if (!sProfileId.isNullOrBlank()) {
            ProfileStore.listProfiles(this).firstOrNull { it.id == sProfileId }
        } else {
            null
        }
        val appTitle = when {
            TalkEngineManager.isListening && standbyMeta != null ->
                "p2pecho [${ProfileStore.displayLabel(activeMeta)} + 📡 ${ProfileStore.displayLabel(standbyMeta)}]"
            !TalkEngineManager.isListening && standbyMeta != null ->
                AppLang.tr(
                    "p2pecho [📡 เฝ้ารอสาย: ${ProfileStore.displayLabel(standbyMeta)}]",
                    "p2pecho [📡 Watching: ${ProfileStore.displayLabel(standbyMeta)}]",
                )
            activeMeta.id != ProfileStore.DEFAULT_PROFILE_ID ->
                "p2pecho [${ProfileStore.displayLabel(activeMeta)}]"
            else ->
                "p2pecho"
        }

        return NotificationCompat.Builder(this, STANDBY_CHANNEL_ID)
            .setContentTitle(
                AppLang.tr(
                    "$appTitle · พร้อมรับสายและแชท (PQ-Hybrid)",
                    "$appTitle · Ready for calls & chat (PQ-Hybrid)",
                )
            )
            .setContentText(
                AppLang.tr(
                    "รอรับสายสนทนาและข้อความเข้ารหัส 1:1",
                    "Listening for encrypted 1:1 voice calls and messages",
                )
            )
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(contentPending)
            .build()
    }

    private fun buildCallNotification(peerName: String, subtitle: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this,
            101,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val hangupIntent = Intent(this, CallForegroundService::class.java).apply {
            action = ACTION_HANGUP
        }
        val hangupPending = PendingIntent.getService(
            this,
            102,
            hangupIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CALL_CHANNEL_ID)
            .setContentTitle("🔒 PQ-Hybrid Call · $peerName")
            .setContentText(subtitle)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(contentPending)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                AppLang.tr("วางสาย", "Hangup"),
                hangupPending,
            )
            .build()
    }
}
