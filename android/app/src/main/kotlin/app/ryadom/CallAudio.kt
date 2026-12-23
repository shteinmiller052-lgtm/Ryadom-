package app.ryadom

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Связь разговора с телефоном: система знает о звонке через Core-Telecom (гарнитуры, обычные звонки, динамик).
 * Если телефон Telecom не поддерживает, звук настраивается напрямую.
 */
class CallAudio(private val context: Context, private val scope: CoroutineScope) {
    interface Listener {
        /** Ответили кнопкой гарнитуры или в машине. */
        fun onAnswer()
        fun onDisconnect()
        fun onMuted(muted: Boolean)
        fun onSpeaker(on: Boolean)
    }

    private val audio = context.getSystemService(AudioManager::class.java)
    private var control: CallControlScope? = null
    private var endpoints = listOf<CallEndpointCompat>()
    private var session: Job? = null
    private var ready = CompletableDeferred<Boolean>()
    private var focus: AudioFocusRequest? = null
    private var tone: ToneGenerator? = null
    private var type = CallAttributesCompat.CALL_TYPE_AUDIO_CALL
    private var current: CallEndpointCompat? = null

    fun begin(name: String, incoming: Boolean, video: Boolean, listener: Listener) {
        val ready = CompletableDeferred<Boolean>().also { ready = it }
        type = if (video) CallAttributesCompat.CALL_TYPE_VIDEO_CALL else CallAttributesCompat.CALL_TYPE_AUDIO_CALL
        session = scope.launch {
            try {
                val telecom = CallsManager(context)
                telecom.registerAppWithTelecom(CallsManager.CAPABILITY_SUPPORTS_VIDEO_CALLING)
                val attributes = CallAttributesCompat(name, Uri.parse("ryadom:call"),
                    if (incoming) CallAttributesCompat.DIRECTION_INCOMING else CallAttributesCompat.DIRECTION_OUTGOING,
                    type, 0)
                telecom.addCall(attributes,
                    onAnswer = { listener.onAnswer() },
                    onDisconnect = { listener.onDisconnect() },
                    onSetActive = {},
                    // Начался обычный звонок. Удержания у нас нет, поэтому честнее завершить разговор.
                    onSetInactive = { listener.onDisconnect() },
                ) {
                    control = this
                    launch { availableEndpoints.collect { endpoints = it } }
                    launch { currentCallEndpoint.collect { current = it; listener.onSpeaker(it.type == CallEndpointCompat.TYPE_SPEAKER) } }
                    var first = true // начальное значение не должно отменить выбор, сделанный до соединения
                    launch { isMuted.collect { if (!first) listener.onMuted(it); first = false } }
                    ready.complete(true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(AppModel.TAG, "Telecom недоступен, звук настраивается напрямую", e)
            } finally {
                control = null
                ready.complete(false)
            }
        }
    }

    /** Трубку взяли здесь: с этого момента микрофон и динамик принадлежат разговору. */
    suspend fun answered() {
        if (ready.await()) control?.answer(type) else takeAudio()
    }

    /** Исходящий: звук нужен сразу, чтобы были слышны гудки. */
    suspend fun dialing() {
        if (!ready.await()) takeAudio()
        tone = runCatching { ToneGenerator(AudioManager.STREAM_VOICE_CALL, 60).apply { startTone(ToneGenerator.TONE_SUP_RINGTONE) } }.getOrNull()
    }

    suspend fun connected() {
        stopTone()
        control?.setActive()
    }

    suspend fun setSpeaker(on: Boolean): Boolean {
        val control = control
        if (control != null) {
            val quiet = listOf(CallEndpointCompat.TYPE_BLUETOOTH, CallEndpointCompat.TYPE_WIRED_HEADSET, CallEndpointCompat.TYPE_EARPIECE)
            val target = if (on) endpoints.firstOrNull { it.type == CallEndpointCompat.TYPE_SPEAKER }
                else quiet.firstNotNullOfOrNull { type -> endpoints.firstOrNull { it.type == type } }
            if (target != null) control.requestEndpointChange(target)
            return target != null
        }
        route(on)
        return true
    }

    /** С камерой телефон держат перед собой, поэтому звук идёт в динамик, если нет наушников. */
    suspend fun preferSpeaker(): Boolean {
        if (ready.await()) return current?.type == CallEndpointCompat.TYPE_EARPIECE && setSpeaker(true)
        val headsets = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET)
        return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.type in headsets } && setSpeaker(true)
    }

    private fun takeAudio() {
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .build().also(audio::requestAudioFocus)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        route(speaker = false)
    }

    @Suppress("DEPRECATION")
    private fun route(speaker: Boolean) {
        if (Build.VERSION.SDK_INT < 31) { audio.isSpeakerphoneOn = speaker; return }
        val order = if (speaker) listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) else listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        order.firstNotNullOfOrNull { type -> audio.availableCommunicationDevices.firstOrNull { it.type == type } }?.let(audio::setCommunicationDevice)
    }

    private fun stopTone() { tone?.release(); tone = null }

    @Suppress("DEPRECATION")
    fun end(cause: Int) {
        stopTone()
        focus?.let {
            audio.abandonAudioFocusRequest(it)
            if (Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice() else audio.isSpeakerphoneOn = false
            audio.mode = AudioManager.MODE_NORMAL
        }
        focus = null
        val session = session
        val control = control
        scope.launch {
            runCatching { control?.disconnect(DisconnectCause(cause)) }
            session?.cancel()
        }
        this.session = null
        this.control = null
    }
}
