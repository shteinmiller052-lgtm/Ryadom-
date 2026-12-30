package app.ryadom

import android.content.Context
import android.media.AudioAttributes
import app.ryadom.core.CallSignal
import app.ryadom.core.IceServer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Картинка одной камеры для экрана. Экран бывает закрыт, когда разговор заканчивается, и отпускает картинку позже, чем WebRTC
 * освобождает свои потоки. Обращение к дорожке в этот момент роняет всё приложение, поэтому после [close] она не трогается.
 */
class CallPicture(private val track: VideoTrack, val egl: EglBase.Context) {
    private val sinks = mutableSetOf<VideoSink>()
    private var isClosed = false

    @Synchronized fun show(on: VideoSink) { if (!isClosed && sinks.add(on)) track.addSink(on) }
    @Synchronized fun hide(from: VideoSink) { if (!isClosed && sinks.remove(from)) track.removeSink(from) }
    @Synchronized internal fun close() {
        if (isClosed) return
        isClosed = true
        sinks.forEach(track::removeSink)
        sinks.clear()
    }
}

/**
 * Звук и видео одного разговора. WebRTC сам шифрует его DTLS-SRTP, а отпечаток ключа
 * приходит внутри сквозного шифрования, поэтому TURN видит только шифротекст.
 */
class CallMedia(private val context: Context, servers: List<IceServer>, private val onCandidate: (CallSignal.Candidate) -> Unit, private val onState: (State) -> Unit,
                private val onCameraLost: () -> Unit = {}) {
    enum class State { Connected, Disconnected, Failed }

    private val factory: PeerConnectionFactory
    private val connection: PeerConnection
    private val microphone: AudioTrack
    /** Общий для кодеков и экрана: картинка не копируется через память. */
    private val egl = EglBase.create()
    private val source: VideoSource
    private val sound: AudioSource
    /** Дорожка есть в каждом звонке, поэтому камеру можно включить без нового согласования. */
    private val ownVideo: VideoTrack
    /** Своя картинка. */
    val ownPicture: CallPicture
    private var camera: Camera? = null
    private val cameraLock = Mutex()
    @Volatile var isFront = true
        private set
    @Volatile private var closed = false

    init {
        initialize(context.applicationContext)
        val audio = JavaAudioDeviceModule.builder(context.applicationContext)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .createAudioDeviceModule()
        factory = PeerConnectionFactory.builder().setAudioDeviceModule(audio)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)).setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        audio.release() // фабрика держит свою ссылку
        val config = PeerConnection.RTCConfiguration(servers.map {
            PeerConnection.IceServer.builder(it.urls).setUsername(it.username.orEmpty()).setPassword(it.credential.orEmpty()).createIceServer()
        }).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY // переход Wi-Fi ↔ LTE без обрыва
            keyType = PeerConnection.KeyType.ECDSA
        }
        connection = checkNotNull(factory.createPeerConnection(config, Observer())) { "Не удалось подготовить звонок." }
        sound = factory.createAudioSource(MediaConstraints())
        microphone = factory.createAudioTrack("audio", sound)
        connection.addTrack(microphone, listOf("call"))
        source = factory.createVideoSource(false)
        ownVideo = factory.createVideoTrack("video", source)
        ownPicture = CallPicture(ownVideo, egl.eglBaseContext)
        ownVideo.setEnabled(false)
        connection.addTrack(ownVideo, listOf("call")).run {
            // При плохой связи уменьшается картинка, а голос остаётся разборчивым.
            parameters = parameters.apply { degradationPreference = RtpParameters.DegradationPreference.BALANCED; encodings.forEach { it.maxBitrateBps = 1_800_000 } }
        }
    }

    /** Запрашивается один раз: каждый новый запрос освобождает прежние дорожки, и картинка собеседника застывает. */
    private val videoLine by lazy { connection.transceivers.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO } }

    /** Обе стороны умеют видео. Известно после обмена предложением и ответом. */
    val canVideo get() = !closed && videoLine?.currentDirection == RtpTransceiver.RtpTransceiverDirection.SEND_RECV
    private val peer = lazy { (videoLine?.receiver?.track() as? VideoTrack)?.let { CallPicture(it, egl.eglBaseContext) } }
    val peerPicture: CallPicture? by peer

    private inner class Camera(front: Boolean) : CameraVideoCapturer.CameraEventsHandler {
        private val cameras = Camera2Enumerator(context)
        private val frames = SurfaceTextureHelper.create("camera", egl.eglBaseContext)
        private val capturer: CameraVideoCapturer

        init {
            val names = cameras.deviceNames
            val name = names.firstOrNull { cameras.isFrontFacing(it) == front } ?: names.firstOrNull()
            if (name == null) { frames.dispose(); error("На телефоне нет камеры.") }
            capturer = cameras.createCapturer(name, this)
            capturer.initialize(frames, context, source.capturerObserver)
            capturer.startCapture(1280, 720, 30)
        }

        fun stop() { runCatching { capturer.stopCapture() }; capturer.dispose(); frames.dispose() }

        override fun onCameraError(message: String?) = lost()
        override fun onCameraFreezed(message: String?) = lost()
        override fun onCameraDisconnected() = lost()
        private fun lost() { if (!closed && camera === this) onCameraLost() }
        override fun onCameraOpening(name: String?) {}
        override fun onFirstFrameAvailable() {}
        override fun onCameraClosed() {}
    }

    /** Камера работает только пока включена: значок камеры на телефоне гаснет сразу после выключения. */
    suspend fun setCamera(on: Boolean, front: Boolean = isFront) = withContext(Dispatchers.IO) {
        cameraLock.withLock {
            if (closed) return@withLock
            if (on == (camera != null) && front == isFront) return@withLock
            camera?.also { camera = null; it.stop() }
            isFront = front
            ownVideo.setEnabled(on)
            if (on) try { camera = Camera(front) } catch (e: Exception) { ownVideo.setEnabled(false); throw e }
        }
    }

    var isMuted: Boolean
        get() = !microphone.enabled()
        set(value) { if (!closed) microphone.setEnabled(!value) }

    suspend fun makeOffer(restart: Boolean): String {
        val options = MediaConstraints().apply { if (restart) mandatory += MediaConstraints.KeyValuePair("IceRestart", "true") }
        val sdp = create { connection.createOffer(it, options) }
        apply { connection.setLocalDescription(it, sdp) }
        return sdp.description
    }

    suspend fun acceptOffer(offer: String): String {
        apply { connection.setRemoteDescription(it, SessionDescription(SessionDescription.Type.OFFER, offer)) }
        val sdp = create { connection.createAnswer(it, MediaConstraints()) }
        apply { connection.setLocalDescription(it, sdp) }
        return sdp.description
    }

    suspend fun acceptAnswer(answer: String) = apply { connection.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }

    fun add(candidates: List<CallSignal.Candidate>) {
        if (!closed) candidates.forEach { connection.addIceCandidate(IceCandidate(it.mid, it.line, it.sdp)) }
    }

    fun close() {
        if (closed) return
        closed = true
        ownVideo.setEnabled(false)
        // Освобождение ждёт потоки WebRTC, поэтому главный поток его не выполняет.
        Thread {
            runBlocking { cameraLock.withLock { camera?.stop(); camera = null } }
            ownPicture.close()
            if (peer.isInitialized()) peer.value?.close()
            connection.dispose()
            ownVideo.dispose()
            microphone.dispose()
            source.dispose()
            sound.dispose()
            factory.dispose()
            egl.release()
        }.start()
    }

    private suspend fun create(start: (SdpObserver) -> Unit): SessionDescription = suspendCancellableCoroutine { c ->
        check(!closed) { "Звонок уже завершён." }
        start(object : Quiet() {
            override fun onCreateSuccess(sdp: SessionDescription) { if (c.isActive) c.resume(sdp) }
            override fun onCreateFailure(error: String?) { if (c.isActive) c.resumeWithException(IllegalStateException(error)) }
        })
    }

    private suspend fun apply(start: (SdpObserver) -> Unit): Unit = suspendCancellableCoroutine { c ->
        check(!closed) { "Звонок уже завершён." }
        start(object : Quiet() {
            override fun onSetSuccess() { if (c.isActive) c.resume(Unit) }
            override fun onSetFailure(error: String?) { if (c.isActive) c.resumeWithException(IllegalStateException(error)) }
        })
    }

    private open class Quiet : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }

    private inner class Observer : PeerConnection.Observer {
        override fun onIceCandidate(c: IceCandidate) { if (!closed) onCandidate(CallSignal.Candidate(c.sdp, c.sdpMLineIndex, c.sdpMid)) }
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            if (closed) return
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> onState(State.Connected)
                PeerConnection.PeerConnectionState.DISCONNECTED -> onState(State.Disconnected)
                PeerConnection.PeerConnectionState.FAILED -> onState(State.Failed)
                else -> {}
            }
        }
        override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(channel: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
    }

    private companion object {
        private var ready = false
        @Synchronized fun initialize(context: Context) {
            if (ready) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
            ready = true
        }
    }
}
