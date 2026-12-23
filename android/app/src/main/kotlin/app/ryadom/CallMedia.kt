package app.ryadom

import android.content.Context
import android.media.AudioAttributes
import app.ryadom.core.CallSignal
import app.ryadom.core.IceServer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Звук одного разговора. WebRTC сам шифрует его DTLS-SRTP, а отпечаток ключа
 * приходит внутри сквозного шифрования, поэтому TURN видит только шифротекст.
 */
class CallMedia(context: Context, servers: List<IceServer>, private val onCandidate: (CallSignal.Candidate) -> Unit, private val onState: (State) -> Unit) {
    enum class State { Connected, Disconnected, Failed }

    private val factory: PeerConnectionFactory
    private val connection: PeerConnection
    private val microphone: AudioTrack
    @Volatile private var closed = false

    init {
        initialize(context.applicationContext)
        val audio = JavaAudioDeviceModule.builder(context.applicationContext)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .createAudioDeviceModule()
        factory = PeerConnectionFactory.builder().setAudioDeviceModule(audio).createPeerConnectionFactory()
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
        microphone = factory.createAudioTrack("audio", factory.createAudioSource(MediaConstraints()))
        connection.addTrack(microphone, listOf("call"))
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
        // Освобождение ждёт потоки WebRTC, поэтому главный поток его не выполняет.
        Thread { connection.dispose(); factory.dispose() }.start()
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
