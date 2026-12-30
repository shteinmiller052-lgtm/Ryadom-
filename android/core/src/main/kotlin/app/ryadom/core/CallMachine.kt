package app.ryadom.core

import kotlinx.serialization.Serializable

/**
 * Чистая логика звонка один на один без WebRTC и Android, поэтому её можно проверить тестами.
 * Правила те же, что в CallMachine.swift: менять их нужно в обоих местах.
 */
class CallMachine(val callId: String, val peer: String, private val ownDevice: String, val direction: Direction) {
    @Serializable enum class Direction { incoming, outgoing }
    @Serializable enum class EndReason(val title: String) {
        local("Звонок завершён"), remote("Звонок завершён"), declined("Не может ответить"), missed("Нет ответа"),
        elsewhere("Ответили на другом телефоне"), failed("Связь не установилась"),
    }

    sealed interface Phase {
        data object Ringing : Phase
        data object Connecting : Phase
        data object Active : Phase
        data object Reconnecting : Phase
        data class Ended(val reason: EndReason) : Phase
    }

    sealed interface Input {
        data class Signal(val signal: CallSignal, val sender: SignalSender) : Input
        data class Server(val record: CallRecord) : Input
        data object UserAnswered : Input
        data object UserEnded : Input
        data object MediaConnected : Input
        data object MediaDisconnected : Input
        data object MediaFailed : Input
        data object ReconnectTimeout : Input
        data object LocalFailure : Input
    }

    sealed interface Effect {
        /** Установить предложение и создать ответ. */
        data class ApplyOffer(val sdp: String) : Effect
        data class ApplyAnswer(val sdp: String) : Effect
        data class AddCandidates(val list: List<CallSignal.Candidate>) : Effect
        /** Собеседник включил или выключил камеру. */
        data class PeerCamera(val on: Boolean) : Effect
        /** Сообщить серверу, что трубку взяли здесь. */
        data object ClaimAnswer : Effect
        data object SendHangup : Effect
        data object ReportDecline : Effect
        data object ReportEnd : Effect
        /** Только звонящий, чтобы не было встречных предложений. */
        data object RestartIce : Effect
        data object StartReconnectTimer : Effect
        data object CancelReconnectTimer : Effect
        data object Connected : Effect
        data class Finish(val reason: EndReason) : Effect
    }

    var phase: Phase = Phase.Ringing
        private set
    /** Устройство собеседника, с которым идёт разговор. Остальные сигналы отбрасываются. */
    var peerDevice: String? = null
        private set
    /** Собеседник позвонил с камерой. */
    var offersVideo = false
        private set
    val isEnded get() = phase is Phase.Ended

    private var pendingOffer: String? = null
    private var answered = false
    private var remoteReady = false
    private var early = listOf<CallSignal.Candidate>()
    private val incoming get() = direction == Direction.incoming

    fun handle(input: Input): List<Effect> {
        if (isEnded) return emptyList()
        return when (input) {
            is Input.Signal -> signal(input.signal, input.sender)
            is Input.Server -> server(input.record)
            Input.UserAnswered -> {
                if (!incoming || phase != Phase.Ringing || answered) return emptyList()
                answered = true
                phase = Phase.Connecting
                val offer = pendingOffer ?: return listOf(Effect.ClaimAnswer) // предложение ещё в пути
                pendingOffer = null
                listOf(Effect.ClaimAnswer) + acceptRemote(Effect.ApplyOffer(offer))
            }
            Input.UserEnded -> end(EndReason.local, Effect.SendHangup, report())
            Input.MediaConnected -> {
                val wasActive = phase == Phase.Active
                phase = Phase.Active
                if (wasActive) emptyList() else listOf(Effect.CancelReconnectTimer, Effect.Connected)
            }
            Input.MediaDisconnected -> if (phase == Phase.Active) reconnect() else emptyList()
            Input.MediaFailed -> when (phase) {
                Phase.Active, Phase.Connecting -> reconnect()
                Phase.Reconnecting -> if (incoming) emptyList() else listOf(Effect.RestartIce)
                else -> emptyList()
            }
            Input.ReconnectTimeout -> if (phase == Phase.Reconnecting) end(EndReason.failed, Effect.SendHangup, Effect.ReportEnd) else emptyList()
            Input.LocalFailure -> end(EndReason.failed, Effect.SendHangup, report())
        }
    }

    private fun report() = if (incoming && !answered) Effect.ReportDecline else Effect.ReportEnd

    private fun reconnect(): List<Effect> {
        phase = Phase.Reconnecting
        return if (incoming) listOf(Effect.StartReconnectTimer) else listOf(Effect.StartReconnectTimer, Effect.RestartIce)
    }

    private fun server(record: CallRecord): List<Effect> {
        if (record.id != callId) return emptyList()
        return when (record.state) {
            CallRecord.State.ringing -> emptyList()
            // На входящем звонке это может быть другой телефон того же человека.
            CallRecord.State.answered -> if (incoming && record.answeredBy != null && record.answeredBy != ownDevice) end(EndReason.elsewhere) else emptyList()
            CallRecord.State.declined -> end(if (incoming) EndReason.elsewhere else EndReason.declined)
            CallRecord.State.missed -> if (phase == Phase.Ringing || !remoteReady) end(EndReason.missed) else emptyList()
            CallRecord.State.ended -> end(EndReason.remote)
        }
    }

    private fun signal(signal: CallSignal, sender: SignalSender): List<Effect> {
        if (signal.callId != callId || sender.userId != peer) return emptyList()
        // Неподписанное устройство не может ни ответить, ни сорвать звонок.
        if (!sender.isTrusted || sender.deviceId != signal.device) return emptyList()
        if (peerDevice != null && peerDevice != sender.deviceId) return emptyList()
        return when (val body = signal.body) {
            is CallSignal.Body.Offer -> {
                if (!incoming) return emptyList()
                peerDevice = sender.deviceId
                if (answered) {
                    if (!body.restart && remoteReady) return emptyList()
                    if (!body.restart) offersVideo = body.video
                    acceptRemote(Effect.ApplyOffer(body.sdp)) + if (body.video && !body.restart) listOf(Effect.PeerCamera(true)) else emptyList()
                } else {
                    pendingOffer = body.sdp
                    offersVideo = body.video
                    if (body.video) listOf(Effect.PeerCamera(true)) else emptyList()
                }
            }
            is CallSignal.Body.Answer -> {
                if (incoming) return emptyList()
                peerDevice = sender.deviceId
                if (phase == Phase.Ringing) phase = Phase.Connecting
                acceptRemote(Effect.ApplyAnswer(body.sdp))
            }
            is CallSignal.Body.Candidates ->
                if (remoteReady) listOf(Effect.AddCandidates(body.list)) else { early = early + body.list; emptyList() }
            is CallSignal.Body.Camera -> listOf(Effect.PeerCamera(body.on))
            CallSignal.Body.Hangup ->
                // Отклонили на одном из телефонов собеседника: сервер подтвердит это для всех.
                if (!incoming && peerDevice == null) emptyList()
                else end(if (incoming && !answered) EndReason.missed else EndReason.remote)
        }
    }

    private fun acceptRemote(effect: Effect): List<Effect> {
        remoteReady = true
        val waiting = early
        early = emptyList()
        return if (waiting.isEmpty()) listOf(effect) else listOf(effect, Effect.AddCandidates(waiting))
    }

    private fun end(reason: EndReason, vararg effects: Effect): List<Effect> {
        phase = Phase.Ended(reason)
        return effects.toList() + Effect.CancelReconnectTimer + Effect.Finish(reason)
    }
}

@Serializable
data class CallHistoryItem(
    val id: String, val peer: String, val direction: CallMachine.Direction, val startedAt: Long,
    /** Секунды разговора или `null`, если соединения не было. */
    val duration: Long?, val reason: CallMachine.EndReason,
    /** Нет в записях, сделанных до появления видео. */
    val isVideo: Boolean = false,
) {
    val isMissed get() = direction == CallMachine.Direction.incoming && reason == CallMachine.EndReason.missed

    /** Строка в переписке, общая с iPhone. */
    val line: String get() {
        val isOutgoing = direction == CallMachine.Direction.outgoing
        val call = if (isVideo) "видеозвонок" else "звонок"
        val title = if (isVideo) "Видеозвонок" else "Звонок"
        return when {
            duration != null -> (if (isOutgoing) "Исходящий " else "Входящий ") + call
            isMissed -> "Пропущенный $call"
            reason == CallMachine.EndReason.failed -> "$title не состоялся"
            reason == CallMachine.EndReason.elsewhere -> "$title принят на другом телефоне"
            !isOutgoing -> "Отклонённый $call"
            reason == CallMachine.EndReason.local -> "Отменённый $call"
            else -> "$title без ответа"
        }
    }
}
