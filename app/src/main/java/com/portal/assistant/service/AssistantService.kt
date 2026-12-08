package com.portal.assistant.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.portal.assistant.PipAnchorActivity
import com.portal.assistant.conversation.AssistantEngine
import com.portal.assistant.conversation.Conversation
import com.portal.assistant.conversation.ConversationHub
import com.portal.assistant.conversation.Trigger
import com.portal.assistant.conversation.backend.Backends
import com.portal.assistant.conversation.create
import com.portal.assistant.system.AppPrefs
import com.portal.assistant.system.LocationProvider
import com.portal.assistant.system.NetworkStatus
import com.portal.assistant.wake.ForegroundWake
import com.portal.assistant.wake.VoskDetector
import com.portal.assistant.wake.WakeModelInstaller
import com.portal.assistant.wake.WakeSetupStatus
import com.portal.commons.DebugLog
import java.io.File

/**
 * Resident foreground service that (a) **stays warm** so a wake doesn't pay a cold process spawn, (b) hosts
 * Foreground wake, and (c) hosts one [AssistantEngine] conversation on demand.
 *
 * **Why resident.** Measurement showed the dominant "hey jarvis" → orange-bar latency was the *cold*
 * start of this process after the wake fired. A warm process starts the conversation far faster. So this
 * service is started at boot ([AssistantBootReceiver]) and after each conversation it returns to
 * **standby** (mic released, no bar) instead of `stopSelf` —
 * keeping the JVM/classes resident for the next wake. [START_STICKY] re-warms it if the system kills it.
 *
 * **Mic discipline is unchanged.** Standby holds NO mic and shows NO bar; the mic is acquired only while a
 * conversation is live (the engine owns it) and released the instant the conversation ends, so Foreground wake
 * can re-arm. The orange bar is up only during LISTENING.
 */
class AssistantService : Service() {

    // Standby <-> one conversation: the live guard, refusals and every way back to standby. This service only builds
    // the conversation and shows the notification; the host owns the rules (see ConversationHostTest).
    private lateinit var conversationHost: ConversationHost

    // Foreground wake: "hey jarvis" while Jarvis counts as foreground (main screen or PiP anchor), on every Portal.
    // This service only forwards what happened; the module owns the detector, the model download, the retry rules
    // and when to ask for the anchor.
    private lateinit var foregroundWake: ForegroundWake

    @Volatile private var prewarmed = false

    // A dream (the doze dream at screen off, or a screen saver) puts every stack to sleep like a screen off does.
    // Only its broadcasts say it's showing; the screen state is read live from PowerManager.
    private var dreaming = false

    private lateinit var mainHandler: Handler
    private var inCall = false

    /**
     * The call watch: a phone or video call (ringing or active) puts the audio mode off `MODE_NORMAL`; a Messenger
     * call on a Portal sets IN_COMMUNICATION and IN_CALL while it's on and NORMAL at its end (gen1 `dumpsys audio`).
     * API 28 has no audio-mode-change callback (`OnModeChangedListener` is API 31), so the mode is read every
     * [CALL_POLL_MS], as portal-wake did. Without it the wake mic, or a live conversation, held the mic through calls.
     */
    private val callWatch = object : Runnable {
        override fun run() {
            syncCall()
            mainHandler.postDelayed(this, CALL_POLL_MS)
        }
    }

    private fun syncCall() {
        val now = getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL
        if (now == inCall) return
        inCall = now
        foregroundWake.callChanged(now) // release the wake mic first …
        conversationHost.callChanged(now) // … then end a live conversation (its end can't re-arm wake mid-call)
    }

    private val sleepReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_DREAMING_STARTED -> dreaming = true
                Intent.ACTION_DREAMING_STOPPED -> dreaming = false
            }
            syncSleep()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DebugLog.file = File(getExternalFilesDir(null), "debug.txt")
        // Pick up a key dropped by the install script (import-once; no-op if none). Lets a non-technical
        // user be set up at install with no typing — they can still change it in Settings later.
        AppPrefs.importProvisionedKeys(applicationContext)
        // Warm the IP-geo cache on every service creation, regardless of which action started it — so a
        // "hey jarvis what's the weather" as the FIRST trigger after install (which arrives via ACTION_START,
        // not the standby branch that runs prewarm) still has a location to inject. Async + self-guarding.
        LocationProvider.refreshIfStale(applicationContext)
        mainHandler = Handler(Looper.getMainLooper())
        foregroundWake = ForegroundWake(
            handsFree = AppPrefs.handsFreeEnabled(applicationContext),
            micPermitted = {
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            },
            online = { NetworkStatus.isOnline(this) },
            model = WakeModelInstaller(filesDir),
            detectors = { modelDir, listener -> VoskDetector(applicationContext, modelDir, listener) },
            io = { task ->
                Thread(task).apply {
                    isDaemon = true
                    name = "wake-model-install"
                }.start()
            },
            main = { task -> mainHandler.post(task) },
            later = { delayMs, task -> mainHandler.postDelayed(task, delayMs) },
            onWake = { conversationHost.start(Trigger.WakeWord) },
            onSetup = WakeSetupStatus::set,
            onHandsFreeStatus = WakeSetupStatus::set,
            pinAnchor = { PipAnchorActivity.pin(applicationContext) },
            unpinAnchor = PipAnchorActivity::unpin,
        )
        conversationHost = ConversationHost(
            buildConversation = ::buildConversation,
            conversationWake = foregroundWake,
            conversationNotices = object : ConversationNotices {
                override fun postNotice(notice: String) = ConversationHub.postNotice(notice)

                override fun clearHistory() = ConversationHub.clearHistory()
            },
            onActiveChanged = { active -> startForeground(NOTIFICATION_ID, buildNotification(active)) },
        )
        // Screen on/off and dreams can't be declared in the manifest: registered for the service's lifetime.
        registerReceiver(
            sleepReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_DREAMING_STARTED)
                addAction(Intent.ACTION_DREAMING_STOPPED)
            },
        )
        syncSleep()
        callWatch.run() // reads the mode now, then every CALL_POLL_MS for the service's life
    }

    /**
     * Tells Foreground wake whether the Portal sleeps (screen off or a dream showing). Also called before each
     * visibility change is forwarded: the screen goes non-interactive before the sleeping stack stops the anchor, but
     * the stop's intent can land before the screen-off broadcast, and Foreground wake must hear of the sleep first.
     */
    private fun syncSleep() {
        val screenOff = !getSystemService(PowerManager::class.java).isInteractive
        foregroundWake.sleepChanged(asleep = screenOff || dreaming)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification(active = conversationHost.live)) // resident; comes up fast
        syncSleep()
        when (intent?.action) {
            ACTION_STOP -> conversationHost.end()

            ACTION_NEW_CONVERSATION -> conversationHost.newConversation()

            ACTION_START -> when (val trigger = TriggerExtras.decode(intent::getStringExtra)) {
                null -> DebugLog.log("START ignored — the intent carries no trigger")
                else -> conversationHost.start(trigger)
            }

            ACTION_FOREGROUND -> foregroundWake.foregrounded()

            ACTION_BACKGROUND -> foregroundWake.backgrounded()

            ACTION_ANCHOR_SHOWN -> foregroundWake.anchorVisibilityChanged(visible = true)

            ACTION_ANCHOR_HIDDEN -> foregroundWake.anchorVisibilityChanged(visible = false)

            ACTION_HANDS_FREE -> foregroundWake.handsFreeChanged(AppPrefs.handsFreeEnabled(applicationContext))

            else -> { // boot / install / app start / sticky restart
                DebugLog.log("AssistantService standby (resident, warm)")
                prewarm()
                foregroundWake.standby() // pins the PiP anchor unless it's already visible
            }
        }
        return START_STICKY // stay resident across kills so the next wake hits a warm process
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(sleepReceiver)
        mainHandler.removeCallbacks(callWatch)
        conversationHost.close() // stop any conversation, without the standby notification update
        foregroundWake.close() // tear down the resident wake detector (releases its model)
        DebugLog.log("AssistantService destroyed → mic released")
    }

    /**
     * One conversation for the host, built per trigger. Which backend + how it authenticates is resolved in one place
     * ([Backends.resolve]), read per conversation so a change in Settings → Backend applies on the next turn with no
     * restart. Foreground wake has already paused its detector (the host's conversationStarting) before the
     * conversation opens the mic.
     */
    private fun buildConversation(onEnded: () -> Unit): Conversation {
        val backendChoice = Backends.resolve(applicationContext)
        // Retry a failed/stale IP-geo lookup (prewarm is one-shot); guarded internally, a no-op when fresh.
        // Result lands for the NEXT conversation — this one opens with whatever's already cached.
        LocationProvider.refreshIfStale(applicationContext)
        return AssistantEngine.create(applicationContext, backendChoice, onEnded)
    }

    /**
     * One-shot, off-thread pre-warm of the *conversation code path* so the first "hey jarvis" doesn't
     * pay it. Keeping the process resident (standby) avoids the cold spawn, but the first conversation
     * still cold-loads [AssistantEngine]/the voice backends/OkHttp + builds the shared clients (~1.5 s measured).
     * Here we build the OkHttp clients, class-load the stack (both backends), pre-resolve the selected
     * backend's host DNS ([Backends.warmDns]), and snapshot the installed tool-provider list. **No mic, no
     * overlay, no socket** is opened — pure warm-up, safe in standby.
     */
    private fun prewarm() {
        if (prewarmed) return
        prewarmed = true
        Thread {
            runCatching {
                com.portal.assistant.util.Http.shared // builds the OkHttpClient (dispatcher + pool)
                com.portal.assistant.util.Http.lanVoice // local voice trust-all client
                Class.forName("com.portal.assistant.gemini.GeminiBackend")
                Class.forName("com.portal.assistant.gemini.GeminiWireFormat")
                Class.forName("com.portal.assistant.conversation.backend.WebSocketVoiceBackend")
                Class.forName("com.portal.assistant.local.LocalBackend")
                Class.forName("com.portal.assistant.local.LocalWireFormat")
                Class.forName("com.portal.assistant.conversation.AssistantEngine")
                Class.forName("com.portal.commons.PcmCapture")
                Class.forName("com.portal.assistant.audio.PcmPlayer")
                Backends.warmDns(applicationContext)
                LocationProvider.refreshIfStale(applicationContext) // cache IP-geo
                // pre-scan installed tool providers off the wake path
                com.portal.assistant.conversation.tools.ExternalToolProvider.warm(applicationContext)
                // pre-scan installed music apps off the wake path
                com.portal.assistant.conversation.tools.PackageCatalog.warmMusicApps(applicationContext)
                // synthesize the Listening tone + build its track off the wake path
                com.portal.assistant.conversation.ListeningTonePlayer.prewarm()
                DebugLog.log("prewarm done (classes + http + dns + tools + music + tone)")
            }.onFailure { DebugLog.log("prewarm failed: ${it.message}") }
        }.apply {
            isDaemon = true
            name = "assistant-prewarm"
        }.start()
    }

    private fun buildNotification(active: Boolean): Notification {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Assistant", NotificationManager.IMPORTANCE_MIN),
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(if (active) "Listening" else "Jarvis ready")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
    }

    companion object {
        // How often the call watch reads the audio mode: portal-wake's stand-down poll, used on gen1 for months. A call
        // gets the mic at most this late; each read is one cheap getter on the main thread.
        private const val CALL_POLL_MS = 250L

        const val ACTION_START = "com.portal.assistant.action.START"
        const val ACTION_STOP = "com.portal.assistant.action.STOP"
        const val ACTION_NEW_CONVERSATION = "com.portal.assistant.action.NEW_CONVERSATION"
        const val ACTION_STANDBY = "com.portal.assistant.action.STANDBY"
        const val ACTION_FOREGROUND = "com.portal.assistant.action.FOREGROUND"
        const val ACTION_BACKGROUND = "com.portal.assistant.action.BACKGROUND"
        const val ACTION_ANCHOR_SHOWN = "com.portal.assistant.action.ANCHOR_SHOWN"
        const val ACTION_ANCHOR_HIDDEN = "com.portal.assistant.action.ANCHOR_HIDDEN"
        const val ACTION_HANDS_FREE = "com.portal.assistant.action.HANDS_FREE"

        private const val CHANNEL_ID = "assistant_listening"
        private const val NOTIFICATION_ID = 1001

        /** Bring the resident service up (or no-op if already up) without starting a conversation. */
        fun standby(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AssistantService::class.java).setAction(ACTION_STANDBY),
            )
        }

        /** The app came on screen: arm Foreground wake — call from the Activity's `onResume`. */
        fun onForeground(context: Context) {
            // startForegroundService (not startService): onPause/onResume can fire as the app transitions and
            // the resident service may have been killed — starting a *foreground* service is allowed from that
            // state on API 28/29, a plain startService can throw BackgroundServiceStartNotAllowed.
            ContextCompat.startForegroundService(
                context,
                Intent(context, AssistantService::class.java).setAction(ACTION_FOREGROUND),
            )
        }

        /** The app left the screen: pause Foreground wake (release the mic) — call from the Activity's `onPause`. */
        fun onBackground(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AssistantService::class.java).setAction(ACTION_BACKGROUND),
            )
        }

        /** The PiP anchor became visible or stopped being visible — call from its `onStart` / `onStop`. */
        fun onAnchorVisibility(context: Context, visible: Boolean) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AssistantService::class.java)
                    .setAction(if (visible) ACTION_ANCHOR_SHOWN else ACTION_ANCHOR_HIDDEN),
            )
        }

        /** The hands-free setting changed (already saved in [AppPrefs]): Foreground wake reads it now. */
        fun onHandsFreeChanged(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AssistantService::class.java).setAction(ACTION_HANDS_FREE),
            )
        }

        /** Start a conversation for [trigger] (a no-op while one is live). */
        fun start(context: Context, trigger: Trigger) {
            val intent = Intent(context, AssistantService::class.java).setAction(ACTION_START)
            TriggerExtras.encode(trigger).forEach(intent::putExtra)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, AssistantService::class.java).setAction(ACTION_STOP))
        }

        /** End any live turn and clear the transcript back to the greeting (the "New conversation" button). */
        fun newConversation(context: Context) {
            context.startService(Intent(context, AssistantService::class.java).setAction(ACTION_NEW_CONVERSATION))
        }
    }
}
