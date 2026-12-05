package org.tegro.yamp.diag

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Runs one probe variant in a media-playback foreground service — the shape the head unit sees from a real player —
 * and keeps the media session parked (paused) for a while afterwards, so the unit can be observed after the claim.
 *
 * Everything it does goes to [ProbeLog] (`files/probe.log`, logcat tag `YAMPROBE`). It never touches the system
 * volume: "silence" is the player's own volume 0.
 */
class ProbeService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var session: MediaSession? = null
    private var exo: ExoPlayer? = null
    private var fake: FakePlayingPlayer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var finishJob: Job? = null
    private val keys by lazy { ProbeKeys(this) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopProbe("stopped by the user")
            return START_NOT_STICKY
        }
        val variant = ProbeVariant.of(intent?.getStringExtra(EXTRA_VARIANT))
        startForeground(NOTIFICATION_ID, notification(variant))
        run(variant)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        release()
        scope.cancel()
        super.onDestroy()
    }

    private fun run(variant: ProbeVariant) {
        val am = getSystemService(AudioManager::class.java)
        ProbeLog.line(this, "PROBE start variant=${variant.id} sdk=${Build.VERSION.SDK_INT} " +
            "musicActive=${am.isMusicActive} streamVol=${am.getStreamVolume(AudioManager.STREAM_MUSIC)}")
        finishJob?.cancel()
        release()
        keys.start()

        val metadata = MediaMetadata.Builder()
            .setTitle("YAMP probe · ${variant.label}")
            .setArtist("active player test")
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .build()

        when (variant) {
            ProbeVariant.SESSION_ONLY, ProbeVariant.FOCUS_ONLY -> {
                val item = MediaItem.Builder().setMediaId("probe").setMediaMetadata(metadata).build()
                val player = FakePlayingPlayer(mainLooper, item)
                fake = player
                attachSession(player)
                if (variant == ProbeVariant.FOCUS_ONLY) requestFocus(am)
                ProbeLog.line(this, "PROBE session=fake state=PLAYING audio=none focus=${variant == ProbeVariant.FOCUS_ONLY}")
                finishJob = scope.launch {
                    delay(2_000)
                    player.setPlaying(false)
                    ProbeLog.line(this@ProbeService, "PROBE claim window over: session parked PAUSED")
                    awaitTeardown()
                }
            }

            ProbeVariant.AUDIO_NO_SESSION -> {
                val player = newExo()
                playSilence(player, metadata, ms = 500)
                ProbeLog.line(this, "PROBE audio=silence(500ms) session=none focus=true")
                finishJob = scope.launch {
                    delay(1_000)
                    player.seekTo(0)
                    player.pause()
                    ProbeLog.line(this@ProbeService, "PROBE claim window over: audio paused, no session")
                    awaitTeardown()
                }
            }

            ProbeVariant.SILENCE_100, ProbeVariant.SILENCE_500, ProbeVariant.SILENCE_1500 -> {
                val ms = when (variant) {
                    ProbeVariant.SILENCE_100 -> 100
                    ProbeVariant.SILENCE_500 -> 500
                    else -> 1_500
                }
                val player = newExo()
                playSilence(player, metadata, ms)
                attachSession(player)
                ProbeLog.line(this, "PROBE audio=silence(${ms}ms) volume=0 session=PLAYING focus=true")
                finishJob = scope.launch {
                    delay(ms.toLong() + 300)
                    player.seekTo(0)
                    player.pause()
                    ProbeLog.line(this@ProbeService, "PROBE claim window over: session parked PAUSED")
                    awaitTeardown()
                }
            }

            ProbeVariant.REAL_AUDIO_ZERO -> {
                val player = newExo()
                val item = MediaItem.Builder()
                    .setUri(android.net.Uri.fromFile(ProbeAudio.tone(this)))
                    .setMediaMetadata(metadata)
                    .build()
                player.setMediaItem(item)
                player.volume = 0f
                player.prepare()
                player.play()
                attachSession(player)
                ProbeLog.line(this, "PROBE audio=tone(1s) volume=0 session=PLAYING focus=true")
                finishJob = scope.launch {
                    delay(1_400)
                    player.seekTo(0)
                    player.pause()
                    ProbeLog.line(this@ProbeService, "PROBE claim window over: session parked PAUSED")
                    awaitTeardown()
                }
            }
        }
    }

    private fun newExo(): ExoPlayer = ExoPlayer.Builder(this)
        .build()
        .apply {
            setAudioAttributes(
                androidx.media3.common.AudioAttributes.Builder()
                    .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                    .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            this@ProbeService.exo = this
        }

    private fun playSilence(player: ExoPlayer, metadata: MediaMetadata, ms: Int) {
        val item = MediaItem.Builder()
            .setUri(android.net.Uri.fromFile(ProbeAudio.silence(this, ms)))
            .setMediaMetadata(metadata)
            .build()
        player.setMediaItem(item)
        player.volume = 0f
        player.prepare()
        player.play()
    }

    private fun attachSession(player: Player) {
        val intent = Intent(this, ProbeActivity::class.java)
        val pending = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        this.session = MediaSession.Builder(this, player)
            .setSessionActivity(pending)
            .setCallback(object : MediaSession.Callback {
                override fun onMediaButtonEvent(
                    session: MediaSession,
                    controllerInfo: MediaSession.ControllerInfo,
                    mediaButtonIntent: android.content.Intent
                ): Boolean {
                    val event = mediaButtonIntent.getParcelableExtra<android.view.KeyEvent>(android.content.Intent.EXTRA_KEY_EVENT)
                    ProbeLog.line(
                        this@ProbeService,
                        "KEY session got key=${event?.keyCode} action=${event?.action} from=${controllerInfo.packageName}"
                    )
                    return super.onMediaButtonEvent(session, controllerInfo, mediaButtonIntent)
                }
            })
            .build()
        ProbeLog.line(this, "PROBE media session created: ${this.session?.token != null}")
    }

    private fun requestFocus(am: AudioManager) {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener { change ->
                ProbeLog.line(this, "PROBE focus change=$change")
            }
            .build()
        val result = am.requestAudioFocus(request)
        focusRequest = request
        ProbeLog.line(this, "PROBE focus request=$result (${if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "granted" else "denied"})")
    }

    /** Keep the session alive so the unit can be checked, then stop on its own. */
    private suspend fun awaitTeardown() {
        val am = getSystemService(AudioManager::class.java)
        ProbeLog.line(this, "PROBE parked: musicActive=${am.isMusicActive} " +
            "session=${session != null} — check the steering keys and the widget now, " +
            "the probe stops in ${KEEP_SECONDS}s")
        delay(KEEP_SECONDS * 1_000L)
        stopProbe("kept for ${KEEP_SECONDS}s")
    }

    private fun stopProbe(reason: String) {
        ProbeLog.line(this, "PROBE stop: $reason")
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun release() {
        keys.stop()
        session?.release()
        session = null
        exo?.release()
        exo = null
        fake = null
        focusRequest?.let { getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Active player probe", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notification(variant: ProbeVariant): Notification {
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, ProbeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            this, 2,
            Intent(this, ProbeActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("YAMP probe · ${variant.label}")
            .setContentText(variant.detail)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The probe is done when the user swipes the task away: nothing to keep alive.
        stopProbe("task removed")
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        private const val CHANNEL = "probe"
        private const val NOTIFICATION_ID = 41
        private const val KEEP_SECONDS = 120
        const val ACTION_STOP = "org.tegro.yamp.diag.PROBE_STOP"
        const val EXTRA_VARIANT = "variant"

        /** Variants A/B need a looper for the fake player. */
        val mainLooper: android.os.Looper get() = android.os.Looper.getMainLooper()

        fun start(context: Context, variant: ProbeVariant) {
            val intent = Intent(context, ProbeService::class.java)
                .putExtra(EXTRA_VARIANT, variant.id)
            startForegroundService(context, intent)
        }

        private fun startForegroundService(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
