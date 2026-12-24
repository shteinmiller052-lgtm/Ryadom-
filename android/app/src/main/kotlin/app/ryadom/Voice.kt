package app.ryadom

import android.content.Context
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import app.ryadom.core.Wave
import app.ryadom.matrix.ChatTimeline
import app.ryadom.matrix.MatrixError
import app.ryadom.matrix.Media
import app.ryadom.matrix.Outgoing
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Записанное, но ещё не отправленное голосовое: его можно прослушать. */
class VoiceNote(val file: File, val duration: Long, val wave: List<Float>)

/** Запись голосовых. Состояние меняется на главном потоке, а с микрофоном работает один отдельный. */
class VoiceRecorder(private val app: Context, private val scope: CoroutineScope, private val files: Attachments, private val say: (String) -> Unit) {
    class Session internal constructor(val room: String) {
        /** Палец отпустили, а запись продолжается. */
        var isFree by mutableStateOf(false)
            internal set
        var elapsed by mutableLongStateOf(0L)
            internal set
        val levels = mutableStateListOf<Float>()
        internal var file: File? = null
        internal var recorder: MediaRecorder? = null
        internal var startedAt = 0L
    }

    private val microphone = Executors.newSingleThreadExecutor { Thread(it, "микрофон") }.asCoroutineDispatcher()
    private val audio = app.getSystemService(AudioManager::class.java)
    // Музыка на время записи замолкает. Начался обычный звонок: записанное остаётся в поле ввода.
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setOnAudioFocusChangeListener { if (it < 0) keep() }.build()
    private val notes = mutableStateMapOf<String, VoiceNote>()

    var active by mutableStateOf<Session?>(null)
        private set

    fun note(room: String): VoiceNote? = notes[room]

    fun start(room: String) {
        if (active != null) return
        val session = Session(room)
        active = session
        audio.requestAudioFocus(focus)
        scope.launch {
            try { withContext(microphone) { open(session) } } catch (e: CancellationException) { throw e } catch (e: Exception) {
                Log.w(AppModel.TAG, "запись", e)
                if (active === session) { release(); say("Не получилось включить микрофон. Возможно, его занимает другое приложение.") }
                return@launch
            }
            while (active === session) {
                delay(STEP)
                val amplitude = withContext(microphone) { runCatching { session.recorder?.maxAmplitude }.getOrNull() } ?: continue
                session.levels += Wave.level(amplitude)
                session.elapsed = SystemClock.elapsedRealtime() - session.startedAt
            }
        }
    }

    private fun open(session: Session) {
        val file = files.newVoice()
        session.file = file
        @Suppress("DEPRECATION")
        val recorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(app) else MediaRecorder()
        try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioChannels(1)
            recorder.setAudioSamplingRate(44_100)
            recorder.setAudioEncodingBitRate(48_000)
            recorder.setMaxDuration(LIMIT)
            recorder.setOnInfoListener { _, what, _ -> if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) scope.launch { if (active === session) keep() } }
            recorder.setOutputFile(file.path)
            recorder.prepare()
            recorder.start()
        } catch (e: Exception) { recorder.release(); file.parentFile?.deleteRecursively(); throw e }
        session.startedAt = SystemClock.elapsedRealtime()
        session.recorder = recorder
    }

    /** Дальше запись идёт без пальца на кнопке. */
    fun free() { active?.isFree = true }

    private fun release(): Session? = active.also { active = null; audio.abandonAudioFocusRequest(focus) }

    /** Останавливает запись. `null`, если записать ничего не успели. */
    suspend fun finish(): VoiceNote? {
        val session = release() ?: return null
        val levels = session.levels.toList()
        return withContext(microphone) {
            val recorder = session.recorder ?: return@withContext null
            val file = checkNotNull(session.file)
            try {
                recorder.stop()
                VoiceNote(file, length(file) ?: (SystemClock.elapsedRealtime() - session.startedAt), Wave.fit(levels, Wave.SIZE)).also { check(it.duration >= SHORTEST) }
            } catch (e: Exception) { // Android так сообщает и о слишком короткой записи
                Log.i(AppModel.TAG, "пустая запись", e)
                file.parentFile?.deleteRecursively()
                null
            } finally { recorder.release() }
        }
    }

    private fun length(file: File): Long? = MediaMetadataRetriever().run { try { setDataSource(file.path); extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() } finally { release() } }

    /** Останавливает запись и оставляет её в поле ввода: отправить или удалить человек решит сам. */
    fun keep() {
        val room = active?.room ?: return
        scope.launch { finish()?.let { notes[room] = it } }
    }

    fun cancel() { scope.launch { finish()?.let(::erase) } }

    fun discard(room: String) { notes.remove(room)?.let(::erase) }

    private fun erase(note: VoiceNote) { scope.launch(Dispatchers.IO) { note.file.parentFile?.deleteRecursively() } }

    /** Отправляет то, что записывается или уже записано. Если не ушло, запись остаётся в поле ввода. */
    suspend fun send(chat: ChatTimeline, room: String, replyTo: String?) {
        val note = notes.remove(room) ?: (if (active?.room == room) finish() else null) ?: return
        try { chat.send(Outgoing(Media.Kind.Audio, note.file, "audio/mp4", duration = note.duration, wave = note.wave), null, replyTo) } catch (e: Exception) { notes[room] = note; throw e }
        erase(note)
    }

    fun clear() { cancel(); notes.keys.toList().forEach(::discard) }

    private companion object {
        const val STEP = 60L
        const val LIMIT = 15 * 60_000
        const val SHORTEST = 500L
    }
}

/**
 * Проигрывает голосовые, одно за раз. Если поднести телефон к уху, звук идёт в разговорный динамик,
 * а когда телефон опускают, прослушивание встаёт на паузу.
 */
class VoicePlayer(private val app: Context, private val scope: CoroutineScope, private val settings: SharedPreferences, private val say: (String) -> Unit) : SensorEventListener {
    /** Что открыто: адрес вложения или путь записи. */
    var current by mutableStateOf<String?>(null)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var position by mutableLongStateOf(0L)
        private set
    private var speedSetting by mutableStateOf(settings.getFloat("voiceSpeed", 1f))
    val speed get() = speedSetting

    private var player: ExoPlayer? = null
    private var onEnd: () -> Unit = {}
    private var opening: Job? = null
    private var ticking: Job? = null

    fun toggle(key: String, onEnd: () -> Unit = {}, file: suspend () -> File) {
        if (current == key) { if (isPlaying) pause() else resume() } else play(key, 0f, onEnd, file)
    }

    /** `part`: откуда начать, доля от 0 до 1. */
    fun play(key: String, part: Float, onEnd: () -> Unit = {}, file: suspend () -> File) {
        if (current == key) { player?.run { if (duration > 0) seekTo((duration * part).toLong()) }; position = player?.currentPosition ?: 0; return resume() }
        stop()
        current = key
        isPlaying = true // кнопка отвечает сразу, а файл может ещё загружаться
        this.onEnd = onEnd
        opening = scope.launch {
            try { open(file(), part) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                Log.w(AppModel.TAG, "голосовое", e)
                stop()
                say((e as? MatrixError.MediaGone)?.message ?: "Голосовое не загрузилось. Проверьте интернет и попробуйте ещё раз.")
            }
        }
    }

    private fun open(file: File, part: Float) {
        val player = ExoPlayer.Builder(app).setAudioAttributes(LOUD, true).setHandleAudioBecomingNoisy(true).build()
        this.player = player
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && part > 0f && position == 0L) player.seekTo((player.duration * part).toLong().also { position = it })
                if (state == Player.STATE_ENDED) { val next = onEnd; stop(); next() }
            }
            override fun onPlayWhenReadyChanged(ready: Boolean, reason: Int) { if (player === this@VoicePlayer.player) { isPlaying = ready; if (ready) listen() else rest() } }
            override fun onPlayerError(error: PlaybackException) { Log.w(AppModel.TAG, "голосовое", error); stop(); say("Телефон не смог проиграть это сообщение.") }
        })
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
        player.setPlaybackSpeed(speed)
        player.playWhenReady = isPlaying
        player.prepare()
    }

    private fun resume() { isPlaying = true; player?.play() }
    fun pause() { isPlaying = false; player?.pause() }

    fun stop() {
        opening?.cancel()
        rest()
        player?.release()
        player = null
        onEnd = {}
        current = null
        isPlaying = false
        position = 0
    }

    fun nextSpeed() {
        speedSetting = when (speed) { 1f -> 1.5f; 1.5f -> 2f; else -> 1f }
        settings.edit().putFloat("voiceSpeed", speed).apply()
        player?.setPlaybackSpeed(speed)
    }

    // Телефон у уха

    private val sensors = app.getSystemService(SensorManager::class.java)
    private val screen = app.getSystemService(PowerManager::class.java).run {
        if (isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "ryadom:voice").apply { setReferenceCounted(false) } else null
    }
    private var isAtEar = false
    /** Поднесён к уху телефон стоит, а не лежит: рука над лежащим телефоном звук не переключает. */
    private var isUpright = false

    private fun listen() {
        ticking?.cancel()
        ticking = scope.launch { while (true) { player?.let { if (it.playbackState == Player.STATE_READY) position = it.currentPosition }; delay(50) } }
        if (screen == null || hasHeadset()) return
        for (type in listOf(Sensor.TYPE_PROXIMITY, Sensor.TYPE_ACCELEROMETER)) sensors.getDefaultSensor(type)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
    }

    private fun rest() {
        ticking?.cancel()
        sensors.unregisterListener(this)
        if (isAtEar) { isAtEar = false; player?.setAudioAttributes(LOUD, true) }
        if (screen?.isHeld == true) screen.release()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) { isUpright = event.values[2] in -7f..7f; return }
        val isNear = event.values[0] < minOf(5f, event.sensor.maximumRange)
        if (isNear && !isAtEar && isUpright && isPlaying) {
            isAtEar = true
            player?.setAudioAttributes(QUIET, false)
            screen?.acquire(20 * 60_000L)
        } else if (!isNear && isAtEar) pause()
    }

    private fun hasHeadset() = app.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type !in BUILT_IN }

    private companion object {
        val LOUD = androidx.media3.common.AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build()
        val QUIET = androidx.media3.common.AudioAttributes.Builder().setUsage(C.USAGE_VOICE_COMMUNICATION).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build()
        val BUILT_IN = setOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE, AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_REMOTE_SUBMIX)
    }
}
