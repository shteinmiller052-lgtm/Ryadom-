package app.ryadom.core

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * Сигнал звонка в том же формате, что на iPhone. Идёт внутри Olm-шифрования от телефона к телефону;
 * отпечаток DTLS из SDP тем самым подтверждён ключами собеседника.
 */
data class CallSignal(val callId: String, val device: String, val body: Body, val sentAt: Long = System.currentTimeMillis()) {
    @Serializable
    data class Candidate(val sdp: String, val line: Int, val mid: String? = null)

    sealed interface Body {
        data class Offer(val sdp: String, val video: Boolean = false, val restart: Boolean = false) : Body
        data class Answer(val sdp: String) : Body
        data class Candidates(val list: List<Candidate>) : Body
        /** Камера отправителя включена или выключена. Старые версии этот сигнал пропускают. */
        data class Camera(val on: Boolean) : Body
        data object Hangup : Body
    }

    fun encode(): String = Wire.json.encodeToString(Wire.serializer(), when (body) {
        is Body.Offer -> Wire(call = callId, device = device, ts = sentAt, type = "offer", sdp = body.sdp, video = body.video, restart = body.restart)
        is Body.Answer -> Wire(call = callId, device = device, ts = sentAt, type = "answer", sdp = body.sdp)
        is Body.Candidates -> Wire(call = callId, device = device, ts = sentAt, type = "candidates", candidates = body.list)
        is Body.Camera -> Wire(call = callId, device = device, ts = sentAt, type = "camera", on = body.on)
        Body.Hangup -> Wire(call = callId, device = device, ts = sentAt, type = "hangup")
    })

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    private data class Wire(
        @EncodeDefault val v: Int = 1, val call: String, val device: String, val ts: Long, val type: String,
        val sdp: String? = null, val video: Boolean? = null, val restart: Boolean? = null, val candidates: List<Candidate>? = null, val on: Boolean? = null,
    ) {
        companion object { val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true } }
    }

    companion object {
        const val EVENT_TYPE = "app.ryadom.call"

        /** `null`, если сигнал повреждён или создан более новой версией. */
        fun decode(text: String): CallSignal? = runCatching {
            val w = Wire.json.decodeFromString(Wire.serializer(), text)
            require(w.v == 1)
            val body = when (w.type) {
                "offer" -> Body.Offer(w.sdp!!, w.video!!, w.restart ?: false)
                "answer" -> Body.Answer(w.sdp!!)
                "candidates" -> Body.Candidates(w.candidates!!)
                "camera" -> Body.Camera(w.on!!)
                "hangup" -> Body.Hangup
                else -> error("неизвестный сигнал")
            }
            CallSignal(w.call, w.device, body, w.ts)
        }.getOrNull()
    }
}

/** Кто на самом деле прислал сигнал, по данным криптографии, а не сервера. */
data class SignalSender(val userId: String, val deviceId: String, /** Устройство подписано ключом своего владельца. */ val isTrusted: Boolean)
