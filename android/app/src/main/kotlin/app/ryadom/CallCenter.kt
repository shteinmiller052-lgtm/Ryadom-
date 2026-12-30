package app.ryadom

import android.Manifest
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.telecom.DisconnectCause
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.ryadom.core.*
import app.ryadom.core.CallMachine.Direction
import app.ryadom.core.CallMachine.Effect
import app.ryadom.core.CallMachine.EndReason
import app.ryadom.core.CallMachine.Input
import app.ryadom.core.CallMachine.Phase
import app.ryadom.matrix.MatrixError
import app.ryadom.matrix.MatrixSession
import app.ryadom.matrix.requireSame
import java.util.UUID
import org.webrtc.EglBase
import org.webrtc.VideoTrack
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer

/** Соединяет сервер, сигналы Matrix, WebRTC и систему Android вокруг логики CallMachine. Работает на главном потоке. */
class CallCenter(private val model: AppModel) {
    inner class Call(val id: String, val peer: String, val name: String, ownDevice: String, val direction: Direction,
                     /** Звонок начат как видеозвонок. */ val isVideo: Boolean) {
        internal val machine = CallMachine(id, peer, ownDevice, direction)
        /** Живёт, пока идёт звонок; завершающие сообщения уходят из общей области. */
        internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + model.crashes.handler)
        internal val effects = Channel<Effect>(Channel.UNLIMITED)
        internal val audio = CallAudio(model.app, model.scope)
        internal var media: CallMedia? = null
        internal var servers: Deferred<List<IceServer>>? = null
        internal var outbox = listOf<CallSignal.Candidate>()
        /** Уже отправленные кандидаты: они повторяются вместе с предложением. */
        internal val offered = mutableListOf<CallSignal.Candidate>()
        internal var reconnect: Job? = null
        val startedAt = System.currentTimeMillis()
        var phase by mutableStateOf<Phase>(Phase.Ringing)
            internal set
        var connectedAt by mutableStateOf<Long?>(null)
            internal set
        var isMuted by mutableStateOf(false)
            internal set
        var isSpeaker by mutableStateOf(false)
            internal set
        var isCameraOn by mutableStateOf(false)
            internal set
        /** Камера включена, но экран звонка сейчас не виден. */
        internal var isCameraPaused = false
        var isPeerCameraOn by mutableStateOf(false)
            internal set
        /** Обе стороны умеют видео. */
        var canVideo by mutableStateOf(false)
            internal set
        var isFront by mutableStateOf(true)
            internal set
        /** Картинки двух камер и то, чем их рисовать. */
        var pictures by mutableStateOf<Pictures?>(null)
            internal set
        /** Короткое пояснение на экране звонка. */
        var hint by mutableStateOf<String?>(null)
            internal set
        internal var camera: Job? = null
        val isIncomingRinging get() = direction == Direction.incoming && phase == Phase.Ringing

        val statusText get() = when (val p = phase) {
            Phase.Ringing -> if (direction == Direction.outgoing) "Звоним…" else if (isVideo) "Входящий видеозвонок" else "Входящий звонок"
            Phase.Connecting -> "Соединяем…"
            Phase.Active -> "На связи"
            Phase.Reconnecting -> "Связь прервалась, восстанавливаем…"
            is Phase.Ended -> p.reason.title
        }
    }

    class Pictures(val own: VideoTrack, val peer: VideoTrack?, val egl: EglBase.Context)

    var current by mutableStateOf<Call?>(null)
        private set
    var history by mutableStateOf(listOf<CallHistoryItem>())
        private set
    /** Разговор свёрнут в маленькое окно поверх других приложений. */
    var isSmall by mutableStateOf(false)
    private val early = mutableMapOf<String, MutableList<Pair<CallSignal, SignalSender>>>()
    private val finished = ArrayDeque<String>()
    private val scope get() = model.scope

    fun show(saved: List<CallHistoryItem>) { history = saved.distinctBy { it.id } }

    val hasMicrophone get() = ContextCompat.checkSelfPermission(model.app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    val hasCamera get() = ContextCompat.checkSelfPermission(model.app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    // Исходящий

    /** Вызывается только с открытого экрана и после разрешений на микрофон и камеру. */
    fun start(member: Member, video: Boolean = false) {
        if (current != null) return showScreen()
        val device = model.vault.load()?.deviceId ?: return
        val call = Call(UUID.randomUUID().toString(), member.userId, member.displayName, device, Direction.outgoing, video)
        adopt(call)
        showScreen()
        CallService.start(model.app)
        call.audio.begin(call.name, incoming = false, video, listener(call))
        call.scope.launch {
            try {
                launch { call.audio.dialing() }
                val (matrix, gate) = model.connect().let { it.matrix to it.gate }
                if (matrix.hasChangedIdentity(member.userId)) throw MatrixError.UntrustedIdentity(member.displayName)
                matrix.requireSame(member.userId)
                call.servers = async { gate.iceServers() }
                val media = prepareMedia(call)
                if (video) setCamera(true, call)
                val sdp = media.makeOffer(restart = false)
                gate.startCall(call.id, member.userId, video)
                send(CallSignal.Body.Offer(sdp, video = call.isCameraOn), call)
                monitor(call)
                call.scope.launch { insist(matrix, sdp, call) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(call, e)
            }
        }
    }

    /**
     * Повторяет предложение, пока на той стороне не взяли трубку. Телефон человека, который только что вошёл, ещё не знает наших ключей
     * и первое предложение отбрасывает. Узнаёт он их из общего чата, поэтому чат создаётся до ответа. Повтор во время вызова ничего не меняет.
     */
    private suspend fun insist(matrix: MatrixSession, sdp: String, call: Call) {
        call.scope.launch { try { matrix.directRoom(call.peer) } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(AppModel.TAG, "чат для звонка", e) } }
        while (true) {
            delay(3000)
            if (call.phase != Phase.Ringing || call.machine.peerDevice != null) return
            try {
                if (matrix.hasChangedIdentity(call.peer)) throw MatrixError.UntrustedIdentity(call.name) // ключи могли появиться только что
                matrix.requireSame(call.peer)
                send(CallSignal.Body.Offer(sdp, video = call.isCameraOn), call)
                if (call.offered.isNotEmpty()) send(CallSignal.Body.Candidates(call.offered.toList()), call)
            } catch (e: CancellationException) { throw e } catch (e: MatrixError.UntrustedIdentity) { return failed(call, e) } catch (e: MatrixError.RoomChanged) { return failed(call, e) } catch (e: Exception) { Log.w(AppModel.TAG, "повтор предложения", e) }
        }
    }

    // Входящий

    fun receive(signal: CallSignal, sender: SignalSender) {
        current?.let { if (it.id == signal.callId) return feed(Input.Signal(signal, sender), it) }
        if (signal.callId in finished || !sender.isTrusted || sender.userId in model.ignored) return
        val isFresh = abs(ServerClock.now() - signal.sentAt) < 90_000
        if (isFresh) early.getOrPut(signal.callId) { mutableListOf() } += signal to sender
        val offer = signal.body as? CallSignal.Body.Offer ?: return
        scope.launch {
            try {
                val (matrix, gate) = model.connect().let { it.matrix to it.gate }
                if (!model.isMember(sender.userId)) model.refresh()
                // Звонить может и тот, кого нет в контактах: его телефон подписан, а вызов ниже подтвердит сервер.
                if (!model.isMember(sender.userId)) withTimeoutOrNull(2000) { model.lookUp(sender.userId) }
                // Сервер подтверждает, что вызов ещё идёт и адресован нам.
                val record = try { gate.waitCall(signal.callId, CallRecord.State.ended) } catch (e: GateError) { if (e.code != "not_found") throw e; null }
                if (record != null && (record.from != sender.userId || record.to != matrix.userId)) return@launch
                if (record?.state != CallRecord.State.ringing) {
                    // Телефон был без сети и узнал о звонке слишком поздно.
                    if ((record == null || record.state == CallRecord.State.missed) && signal.callId !in finished) {
                        remember(CallHistoryItem(signal.callId, sender.userId, Direction.incoming, signal.sentAt, null, EndReason.missed, offer.video))
                    }
                    return@launch
                }
                if (!isFresh) return@launch
                current?.let {
                    if (it.direction == Direction.outgoing && it.peer == sender.userId && it.phase == Phase.Ringing && signal.callId < it.id) {
                        // Двое набрали друг друга одновременно: остаётся звонок с меньшим номером.
                        feed(Input.UserEnded, it)
                        current = null
                    }
                }
                if (current == null && signal.callId !in finished) ring(signal.callId, sender.userId, matrix.deviceId, offer.video)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(AppModel.TAG, "входящий звонок", e)
            }
        }
    }

    private fun ring(id: String, from: String, ownDevice: String, video: Boolean) {
        val call = Call(id, from, model.name(from), ownDevice, Direction.incoming, video)
        adopt(call)
        model.notices.incoming(call.name, video)
        if (model.isOnScreen) showScreen()
        call.audio.begin(call.name, incoming = true, video, listener(call))
        early.remove(id)?.forEach { (signal, sender) -> feed(Input.Signal(signal, sender), call) }
        call.scope.launch {
            try {
                val services = model.connect()
                if (services.matrix.hasChangedIdentity(from)) throw MatrixError.UntrustedIdentity(call.name)
                call.servers = async { services.gate.iceServers() }
                monitor(call)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(call, e)
            }
        }
    }

    // Общая часть

    private fun adopt(call: Call) {
        current = call
        model.recorder.keep()
        model.player.pause()
        // Действия выполняются строго по порядку, иначе ICE-кандидат может обогнать SDP.
        call.scope.launch { for (effect in call.effects) run(effect, call) }
    }

    private fun listener(call: Call) = object : CallAudio.Listener {
        override fun onAnswer() { scope.launch { if (current === call) answer() } }
        override fun onDisconnect() { scope.launch { feed(Input.UserEnded, call) } }
        override fun onMuted(muted: Boolean) { scope.launch { setMuted(call, muted) } }
        override fun onSpeaker(on: Boolean) { scope.launch { call.isSpeaker = on } }
    }

    /** Экран звонка: новый, вернувшийся из-под других приложений или развёрнутый из маленького окна. */
    fun showScreen() {
        model.app.startActivity(Intent(model.app, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun failed(call: Call, error: Exception) {
        Log.w(AppModel.TAG, "звонок", error)
        if (call.machine.isEnded) return
        model.alert = error.message ?: "Связь не установилась."
        feed(Input.LocalFailure, call)
    }

    private suspend fun prepareMedia(call: Call): CallMedia {
        call.media?.let { return it }
        // Без адресов TURN звонок ещё возможен внутри одной сети, но не стоит обещать связь.
        val servers = call.servers?.await() ?: model.connect().gate.iceServers()
        call.media?.let { return it }
        return CallMedia(model.app, servers,
            onCandidate = { candidate -> scope.launch { queue(candidate, call) } },
            onState = { state ->
                scope.launch {
                    feed(when (state) {
                        CallMedia.State.Connected -> Input.MediaConnected
                        CallMedia.State.Disconnected -> Input.MediaDisconnected
                        CallMedia.State.Failed -> Input.MediaFailed
                    }, call)
                }
            },
            onCameraLost = { scope.launch { if (call.isCameraOn) { setCamera(false, call); call.hint = "Камера отключилась"; tellCamera(call) } } },
        ).also { it.isMuted = call.isMuted; call.media = it; call.pictures = Pictures(it.ownVideo, null, it.eglContext) }
    }

    /** Кандидаты копятся четверть секунды и уходят одним сообщением. */
    private fun queue(candidate: CallSignal.Candidate, call: Call) {
        call.outbox += candidate
        if (call.outbox.size > 1) return
        call.scope.launch {
            delay(250)
            val batch = call.outbox
            call.outbox = emptyList()
            call.offered += batch
            for (pause in listOf(0L, 1000L, 3000L)) {
                delay(pause)
                try { return@launch send(CallSignal.Body.Candidates(batch), call) } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(AppModel.TAG, "кандидаты", e) }
            }
        }
    }

    private suspend fun send(body: CallSignal.Body, call: Call) {
        val matrix = model.connect().matrix
        matrix.send(CallSignal(call.id, matrix.deviceId, body), call.peer, call.machine.peerDevice)
    }

    /** Следит за состоянием вызова на сервере: отмена, ответ на другом телефоне, отбой. */
    private fun monitor(call: Call) = call.scope.launch {
        var known = CallRecord.State.ringing
        while (isActive && !call.machine.isEnded) {
            try {
                val record = model.connect().gate.waitCall(call.id, known)
                known = record.state
                feed(Input.Server(record), call)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is GateError && e.code == "not_found") {
                    if (call.phase == Phase.Ringing) feed(Input.LocalFailure, call)
                    return@launch
                }
                delay(2000)
            }
        }
    }

    private fun feed(input: Input, call: Call) {
        val effects = call.machine.handle(input)
        call.phase = call.machine.phase
        for (effect in effects) when (effect) {
            is Effect.Finish -> finish(call, effect.reason)
            // Прощальные сообщения не должны зависеть от области, которая сейчас закроется.
            Effect.SendHangup -> scope.launch { runCatching { send(CallSignal.Body.Hangup, call) } }
            Effect.ReportDecline -> scope.launch { runCatching { model.connect().gate.declineCall(call.id) } }
            Effect.ReportEnd -> scope.launch { runCatching { model.connect().gate.endCall(call.id) } }
            is Effect.PeerCamera -> call.isPeerCameraOn = effect.on
            Effect.CancelReconnectTimer -> call.reconnect?.cancel()
            Effect.StartReconnectTimer -> {
                call.reconnect?.cancel()
                call.reconnect = call.scope.launch {
                    // Пока сеть не вернулась, звонящий повторяет попытку.
                    repeat(4) {
                        delay(10_000)
                        if (call.phase == Phase.Reconnecting) feed(Input.MediaFailed, call)
                    }
                    feed(Input.ReconnectTimeout, call)
                }
            }
            else -> call.effects.trySend(effect)
        }
    }

    private suspend fun run(effect: Effect, call: Call) {
        try {
            when (effect) {
                is Effect.ApplyOffer -> {
                    send(CallSignal.Body.Answer(prepareMedia(call).acceptOffer(effect.sdp)), call)
                    val isFirst = call.pictures?.peer == null
                    settleVideo(call)
                    if (isFirst && call.machine.offersVideo && call.canVideo) {
                        if (hasCamera) setCamera(true, call)
                        tellCamera(call)
                    }
                }
                is Effect.ApplyAnswer -> {
                    call.media?.acceptAnswer(effect.sdp)
                    settleVideo(call)
                }
                is Effect.AddCandidates -> call.media?.add(effect.list)
                Effect.ClaimAnswer -> {
                    val gate = model.connect().gate
                    try { gate.answerCall(call.id) } catch (e: GateError) {
                        if (e.code != "state") throw e
                        feed(Input.Server(gate.waitCall(call.id, CallRecord.State.ringing)), call)
                    }
                }
                Effect.RestartIce -> call.media?.let { send(CallSignal.Body.Offer(it.makeOffer(restart = true), video = call.isCameraOn, restart = true), call) }
                Effect.Connected -> {
                    call.audio.connected()
                    if (call.connectedAt == null) {
                        val now = System.currentTimeMillis()
                        call.connectedAt = now
                        model.notices.updateOngoing(call.name, now)
                    }
                }
                else -> {}
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (effect != Effect.RestartIce) failed(call, e) // при перезапуске сети ещё может не быть, таймер повторит
        }
    }

    private fun finish(call: Call, reason: EndReason) {
        call.scope.cancel()
        call.isCameraOn = false
        call.isPeerCameraOn = false
        call.pictures = null
        call.media?.close()
        call.audio.end(when (reason) {
            EndReason.local, EndReason.failed -> DisconnectCause.LOCAL
            EndReason.missed -> DisconnectCause.MISSED
            EndReason.declined -> DisconnectCause.REJECTED
            EndReason.remote, EndReason.elsewhere -> DisconnectCause.REMOTE
        })
        CallService.stop()
        model.notices.clearCall()
        finished.addLast(call.id)
        if (finished.size > 50) finished.removeFirst()
        early.remove(call.id)
        remember(CallHistoryItem(call.id, call.peer, call.direction, call.startedAt, call.connectedAt?.let { (System.currentTimeMillis() - it) / 1000 }, reason, call.isVideo))
        // Полторы секунды экран объясняет, чем закончился разговор.
        scope.launch {
            delay(if (reason == EndReason.local) 200 else 1500)
            if (current === call) current = null
        }
    }

    private fun remember(item: CallHistoryItem) {
        if (history.any { it.id == item.id }) return
        history = (listOf(item) + history).take(500)
        val snapshot = history
        scope.launch(Dispatchers.IO) { runCatching { model.vault.write("calls", HISTORY, snapshot) } }
        if (item.isMissed) model.notices.missed(item.id, model.name(item.peer))
    }

    // Кнопки

    /** Вызывается с экрана звонка: только видимое приложение может включить микрофон. */
    fun answer() {
        val call = current ?: return
        if (!call.isIncomingRinging) return
        model.notices.clearCall()
        CallService.start(model.app)
        call.scope.launch { call.audio.answered() }
        feed(Input.UserAnswered, call)
    }

    fun hangUp() { current?.let { feed(Input.UserEnded, it) } }

    fun toggleMute() { current?.let { setMuted(it, !it.isMuted) } }

    private fun setMuted(call: Call, muted: Boolean) {
        call.isMuted = muted
        call.media?.isMuted = muted
    }

    fun toggleSpeaker() {
        val call = current ?: return
        val on = !call.isSpeaker
        call.scope.launch { if (call.audio.setSpeaker(on)) call.isSpeaker = on }
    }

    // Камера

    private suspend fun setCamera(on: Boolean, call: Call) {
        try {
            call.media?.setCamera(on)
            call.isCameraOn = on
            if (on) call.scope.launch { call.audio.preferSpeaker() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(AppModel.TAG, "камера", e)
            call.isCameraOn = false
            call.hint = "Камера не включилась"
        }
    }

    /** Сигналы уходят по порядку: собеседник должен узнать последнее состояние, а не случайное. */
    private fun tellCamera(call: Call) {
        val previous = call.camera
        call.camera = call.scope.launch {
            previous?.join()
            for (pause in listOf(0L, 1000L, 3000L)) {
                delay(pause)
                try { return@launch send(CallSignal.Body.Camera(call.isCameraOn && !call.isCameraPaused), call) } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(AppModel.TAG, "сигнал камеры", e) }
            }
        }
    }

    /** Вызывается после разрешения на камеру. */
    fun toggleCamera() {
        val call = current ?: return
        if (!call.canVideo && !call.isCameraOn) return
        call.hint = null
        call.scope.launch { setCamera(!call.isCameraOn, call); tellCamera(call) }
    }

    fun flipCamera() {
        val call = current ?: return
        call.scope.launch {
            val media = call.media ?: return@launch
            if (!call.isCameraOn) return@launch
            try { media.setCamera(true, front = !media.isFront) } catch (e: CancellationException) { throw e } catch (e: Exception) { setCamera(false, call); call.hint = "Камера не включилась"; tellCamera(call) }
            call.isFront = media.isFront
        }
    }

    /** Свёрнутое приложение не снимает. Собеседник увидит аватар, а не застывший кадр. */
    fun screenVisible(isVisible: Boolean) {
        val call = current ?: return
        if (!call.isCameraOn || call.isCameraPaused == !isVisible) return
        call.isCameraPaused = !isVisible
        call.scope.launch {
            runCatching { call.media?.setCamera(isVisible) }.onFailure { if (isVisible) setCamera(false, call) }
            tellCamera(call)
        }
    }

    /** После обмена описаниями видно, умеет ли собеседник видео. */
    private suspend fun settleVideo(call: Call) {
        val media = call.media ?: return
        call.canVideo = media.canVideo
        call.pictures = Pictures(media.ownVideo, media.peerVideo, media.eglContext)
        if (!call.canVideo && call.isCameraOn) {
            setCamera(false, call)
            call.hint = "У собеседника версия без видео"
        }
    }

    fun clear() {
        hangUp()
        history = emptyList()
        early.clear()
    }

    internal companion object { val HISTORY = ListSerializer(CallHistoryItem.serializer()) }
}

/** Пока идёт разговор, Android не отбирает микрофон, даже если экран погашен. */
class CallService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val model = (application as RyadomApplication).model
        val call = model.calls.current
        val types = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
            (if (model.calls.hasMicrophone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) else 0
        try {
            ServiceCompat.startForeground(this, Notices.ID_CALL, model.notices.ongoing(call?.name ?: "Звонок", call?.connectedAt), types)
            running = this
        } catch (e: Exception) {
            Log.w(AppModel.TAG, "служба звонка", e)
            stopSelf()
        }
        if (call == null || call.phase is Phase.Ended) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() { if (running === this) running = null }
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private var running: CallService? = null

        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, CallService::class.java)) }
                .onFailure { Log.w(AppModel.TAG, "запуск службы звонка", it) }
        }

        /** Служба, которая ещё только запускается, увидит конец звонка сама: остановить её раньше времени Android не разрешает. */
        fun stop() { running?.stopSelf() }
    }
}

/** Кнопки «Отклонить» и «Завершить» в уведомлении, «Завершить» и «Микрофон» в маленьком окне. */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = (context.applicationContext as RyadomApplication).model.calls.run { if (intent.action == MUTE) toggleMute() else hangUp() }

    companion object { const val MUTE = "app.ryadom.MUTE" }
}
