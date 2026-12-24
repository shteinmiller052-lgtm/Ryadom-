import Foundation

/// Чистая логика звонка один на один без WebRTC и CallKit, поэтому её можно проверить тестами.
/// Вход: события; выход: список действий, которые выполняет CallCenter в приложении.
public struct CallMachine: Sendable {
    public enum Direction: String, Codable, Sendable { case incoming, outgoing }
    public enum Phase: Equatable, Sendable { case ringing, connecting, active, reconnecting, ended(EndReason) }
    public enum EndReason: String, Codable, Sendable { case local, remote, declined, missed, elsewhere, failed, insecure }

    public enum Input: Sendable {
        case signal(CallSignal, SignalSender)
        case userAnswered
        case userEnded
        case server(CallRecord)
        case mediaConnected, mediaDisconnected, mediaFailed
        case reconnectTimeout
        case localFailure
    }

    public enum Effect: Equatable, Sendable {
        case applyOffer(sdp: String)        // установить предложение и создать ответ
        case applyAnswer(sdp: String)
        case addCandidates([CallSignal.Candidate])
        case peerCamera(Bool)               // собеседник включил или выключил камеру
        case claimAnswer                    // сообщить серверу, что трубку взяли здесь
        case sendHangup
        case reportServer(ServerAction)
        case restartICE                     // только звонящий, чтобы не было встречных предложений
        case startReconnectTimer, cancelReconnectTimer
        case connected
        case finish(EndReason)
    }
    public enum ServerAction: Equatable, Sendable { case decline, end }

    public let callID: String
    public let peer: String
    public let ownDevice: String
    public let direction: Direction
    public private(set) var phase: Phase = .ringing
    /// Устройство собеседника, с которым идёт разговор. Остальные сигналы отбрасываются.
    public private(set) var peerDevice: String?

    /// Собеседник позвонил с камерой.
    public private(set) var offersVideo = false

    private var pendingOffer: String?
    private var answered = false
    private var remoteReady = false
    private var early: [CallSignal.Candidate] = []

    public init(callID: String, peer: String, ownDevice: String, direction: Direction) {
        self.callID = callID
        self.peer = peer
        self.ownDevice = ownDevice
        self.direction = direction
    }

    public var isEnded: Bool { if case .ended = phase { true } else { false } }

    public mutating func handle(_ input: Input) -> [Effect] {
        guard !isEnded else { return [] }
        switch input {
        case let .signal(signal, sender): return handle(signal, from: sender)

        case .userAnswered:
            guard direction == .incoming, phase == .ringing, !answered else { return [] }
            answered = true
            phase = .connecting
            guard let offer = pendingOffer else { return [.claimAnswer] } // предложение ещё в пути
            pendingOffer = nil
            return [.claimAnswer] + acceptRemote(.applyOffer(sdp: offer))

        case .userEnded:
            if direction == .incoming && !answered { return end(.local, [.sendHangup, .reportServer(.decline)]) }
            return end(.local, [.sendHangup, .reportServer(.end)])

        case let .server(record):
            guard record.id == callID else { return [] }
            switch record.state {
            case .ringing: return []
            case .answered:
                // На входящем звонке это может быть другой телефон того же человека.
                if direction == .incoming, let device = record.answeredBy, device != ownDevice { return end(.elsewhere) }
                return []
            case .declined: return end(direction == .incoming ? .elsewhere : .declined)
            case .missed: return phase == .ringing || !remoteReady ? end(.missed) : []
            case .ended: return end(.remote)
            }

        case .mediaConnected:
            let wasActive = phase == .active
            phase = .active
            return wasActive ? [] : [.cancelReconnectTimer, .connected]

        case .mediaDisconnected:
            guard phase == .active else { return [] }
            phase = .reconnecting
            return [.startReconnectTimer] + (direction == .outgoing ? [.restartICE] : [])

        case .mediaFailed:
            if phase == .active || phase == .connecting {
                phase = .reconnecting
                return [.startReconnectTimer] + (direction == .outgoing ? [.restartICE] : [])
            }
            return phase == .reconnecting && direction == .outgoing ? [.restartICE] : []

        case .reconnectTimeout:
            return phase == .reconnecting ? end(.failed, [.sendHangup, .reportServer(.end)]) : []

        case .localFailure:
            return end(.failed, [.sendHangup, .reportServer(direction == .incoming && !answered ? .decline : .end)])
        }
    }

    private mutating func handle(_ signal: CallSignal, from sender: SignalSender) -> [Effect] {
        guard signal.callID == callID, sender.userID == peer else { return [] }
        // Неподписанное устройство не может ни ответить, ни сорвать звонок.
        guard sender.isTrusted, sender.deviceID == signal.device else { return [] }
        if let peerDevice, peerDevice != sender.deviceID { return [] }

        switch signal.body {
        case let .offer(sdp, video, restart):
            guard direction == .incoming else { return [] }
            peerDevice = sender.deviceID
            if answered {
                guard restart || !remoteReady else { return [] }
                if !restart { offersVideo = video }
                return acceptRemote(.applyOffer(sdp: sdp)) + (video && !restart ? [.peerCamera(true)] : [])
            }
            pendingOffer = sdp
            offersVideo = video
            return video ? [.peerCamera(true)] : []

        case let .answer(sdp):
            guard direction == .outgoing else { return [] }
            peerDevice = sender.deviceID
            if phase == .ringing { phase = .connecting }
            return acceptRemote(.applyAnswer(sdp: sdp))

        case let .candidates(list):
            if remoteReady { return [.addCandidates(list)] }
            early += list
            return []

        case let .camera(on): return [.peerCamera(on)]

        case .hangup:
            if direction == .outgoing && peerDevice == nil {
                // Отклонили на одном из телефонов собеседника. Сервер подтвердит это для всех.
                return []
            }
            return end(direction == .incoming && !answered ? .missed : .remote)
        }
    }

    private mutating func acceptRemote(_ effect: Effect) -> [Effect] {
        remoteReady = true
        defer { early = [] }
        return early.isEmpty ? [effect] : [effect, .addCandidates(early)]
    }

    private mutating func end(_ reason: EndReason, _ effects: [Effect] = []) -> [Effect] {
        phase = .ended(reason)
        return effects + [.cancelReconnectTimer, .finish(reason)]
    }
}

public struct CallHistoryItem: Codable, Identifiable, Equatable, Sendable {
    public let id: String
    public let peer: String
    public let direction: CallMachine.Direction
    public let startedAt: Date
    public let duration: TimeInterval?
    public let reason: CallMachine.EndReason
    /// Нет в записях, сделанных до появления видео.
    public let isVideo: Bool?
    public var isMissed: Bool { direction == .incoming && reason == .missed }

    public init(id: String, peer: String, direction: CallMachine.Direction, startedAt: Date, duration: TimeInterval?, reason: CallMachine.EndReason, isVideo: Bool = false) {
        self.id = id
        self.peer = peer
        self.direction = direction
        self.startedAt = startedAt
        self.duration = duration
        self.reason = reason
        self.isVideo = isVideo
    }
}

extension CallHistoryItem {
    /// Подпись звонка в переписке.
    public var title: String {
        let what = isVideo == true ? "видеозвонок" : "звонок"
        if duration != nil { return (direction == .outgoing ? "Исходящий " : "Входящий ") + what }
        if isMissed { return "Пропущенный " + what }
        let plain = isVideo == true ? "Видеозвонок" : "Звонок"
        return switch reason {
        case .local where direction == .outgoing: "Отменённый " + what
        case .local, .declined: "Отклонённый " + what
        case .elsewhere: plain + " принят на другом телефоне"
        case .failed, .insecure: plain + " не состоялся"
        case .missed, .remote: plain + " без ответа"
        }
    }

    /// Куда поставить звонки среди сообщений: номер сообщения, перед которым стоит звонок, в порядке времени.
    /// Звонок старше первого загруженного сообщения ждёт, пока догрузят историю.
    public static func places(of calls: [CallHistoryItem], among dates: [Date], isWhole: Bool) -> [(before: Int, call: CallHistoryItem)] {
        var next = 0
        return calls.sorted { $0.startedAt < $1.startedAt }.compactMap { call in
            while next < dates.count, dates[next] <= call.startedAt { next += 1 }
            return next == 0 && !isWhole ? nil : (next, call)
        }
    }
}
