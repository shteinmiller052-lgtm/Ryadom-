import AVFoundation
import CallKit
import Observation
import PushKit
import RyadomCore
import RyadomMatrix
import UIKit
import WebRTC

/// Соединяет CallKit, PushKit, сервер, сигналы Matrix и WebRTC вокруг логики CallMachine.
@MainActor @Observable
final class CallCenter: NSObject {
    @MainActor @Observable
    final class Call: Identifiable {
        let id: String
        let uuid: UUID
        let peer: String
        let name: String
        let direction: CallMachine.Direction
        let startedAt = Date()
        var connectedAt: Date?
        var isMuted = false
        var isSpeaker = false
        /// Звонок начат как видеозвонок.
        let isVideo: Bool
        fileprivate(set) var isCameraOn = false
        fileprivate(set) var isPeerCameraOn = false
        /// Обе стороны умеют видео.
        fileprivate(set) var canVideo = false
        fileprivate(set) var isFront = true
        fileprivate(set) var ownVideo: RTCVideoTrack?
        fileprivate(set) var peerVideo: RTCVideoTrack?
        /// Звонок свёрнут в маленькое окно, видно остальное приложение.
        var isSmall = false
        var hasVideo: Bool { isCameraOn || isPeerCameraOn }
        /// Картинка собеседника, если её можно показать.
        var peerTrack: RTCVideoTrack? { isPeerCameraOn && connectedAt != nil ? peerVideo : nil }
        /// Короткое пояснение на экране звонка.
        fileprivate(set) var hint: String?
        fileprivate(set) var machine: CallMachine
        @ObservationIgnored fileprivate var media: CallMedia?
        @ObservationIgnored fileprivate var servers: Task<[ICEServer], Error>?
        @ObservationIgnored fileprivate var outbox: [CallSignal.Candidate] = []
        @ObservationIgnored fileprivate var tasks: [Task<Void, Never>] = []
        @ObservationIgnored fileprivate var chain: Task<Void, Never>?
        @ObservationIgnored fileprivate var reconnect: Task<Void, Never>?

        fileprivate init(id: String, uuid: UUID, peer: String, name: String, ownDevice: String, direction: CallMachine.Direction, isVideo: Bool) {
            self.id = id
            self.uuid = uuid
            self.peer = peer
            self.name = name
            self.direction = direction
            self.isVideo = isVideo
            machine = CallMachine(callID: id, peer: peer, ownDevice: ownDevice, direction: direction)
        }

        var statusText: String {
            switch machine.phase {
            case .ringing: direction == .outgoing ? "Звоним…" : isVideo ? "Входящий видеозвонок" : "Входящий звонок"
            case .connecting: "Соединяем…"
            case .active: "На связи"
            case .reconnecting: "Связь прервалась, восстанавливаем…"
            case let .ended(reason): reason.title
            }
        }
    }

    private(set) var current: Call?
    private(set) var history: [CallHistoryItem] = SharedStore.read([CallHistoryItem].self, "calls.json") ?? []
    /// Последняя ошибка для экрана: звонок не должен исчезать молча.
    var notice: String?
    /// Звонку помешал запрет микрофона или камеры: рядом с объяснением нужна кнопка в настройки.
    var isForbidden = false
    private(set) var hasVoIPToken = false

    @ObservationIgnored private let provider: CXProvider
    @ObservationIgnored private let controller = CXCallController()
    @ObservationIgnored private var registry: PKPushRegistry?
    @ObservationIgnored private var early: [String: [(CallSignal, SignalSender)]] = [:]
    @ObservationIgnored private var finished: [String] = []
    @ObservationIgnored private let ringback = Ringback()
    @ObservationIgnored private var voipToken: String?
    /// Можно ли принимать вызов от этого человека. Имя незнакомца узнаёт у сервера.
    @ObservationIgnored var whoIs: ((String) async -> Bool)?
    @ObservationIgnored var onIdle: (() -> Void)?
    /// Возвращает подключённые службы, при необходимости поднимая их после push.
    @ObservationIgnored var services: (() async throws -> (MatrixSession, GateClient))?

    override init() {
        let config = CXProviderConfiguration()
        config.supportsVideo = true
        config.maximumCallGroups = 1
        config.maximumCallsPerCallGroup = 1
        config.supportedHandleTypes = [.generic]
        config.includesCallsInRecents = false // список звонков не уходит в iCloud
        provider = CXProvider(configuration: config)
        super.init()
        provider.setDelegate(self, queue: nil)
        let audio = RTCAudioSession.sharedInstance()
        audio.useManualAudio = true // микрофон включается, только когда CallKit это разрешил
        audio.isAudioEnabled = false
        // Камера работает и в маленьком окне поверх других приложений. Но iOS отбирает её, если окно закрыли, убрали за край
        // или камеру занял кто-то ещё. Тогда собеседник увидит аватар, а не застывший кадр.
        for (name, on) in [(AVCaptureSession.wasInterruptedNotification, false), (AVCaptureSession.interruptionEndedNotification, true)] {
            NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] note in
                let session = note.object as? AVCaptureSession
                MainActor.assumeIsolated {
                    guard let self, let call = self.current, call.isCameraOn, call.canVideo, session === call.media?.session else { return }
                    self.tellCamera(on, call)
                }
            }
        }
    }

    // MARK: Токен VoIP

    func startVoIPPush() {
        #if !FREE_SIGNING
        guard registry == nil else { return }
        let registry = PKPushRegistry(queue: .main)
        registry.delegate = self
        registry.desiredPushTypes = [.voIP]
        self.registry = registry
        #endif
    }

    func uploadVoIPToken() async throws {
        guard let voipToken, let (_, gate) = try await services?() else { return }
        try await gate.registerPush(.voip, token: voipToken, sandbox: AppInfo.isSandbox)
    }

    // MARK: Исходящий

    func start(to member: Member, video: Bool = false) {
        guard current == nil else { return }
        #if DEBUG
        if Demo.isOn { return startDemo(to: member, video: video) }
        #endif
        Task {
            guard await AVAudioApplication.requestRecordPermission() else {
                isForbidden = true
                notice = "Микрофон запрещён, и вас не будет слышно. Включите его в настройках."
                return
            }
            if video, await !AVCaptureDevice.requestAccess(for: .video) {
                isForbidden = true
                notice = "Камера запрещена. Включите её в настройках, чтобы звонить с видео."
                return
            }
            guard current == nil else { return }
            let uuid = UUID()
            let action = CXStartCallAction(call: uuid, handle: CXHandle(type: .generic, value: member.displayName))
            action.isVideo = video
            pending = (uuid, member, video)
            do { try await controller.request(CXTransaction(action: action)) } catch {
                pending = nil
                notice = "iPhone не разрешил начать звонок. Возможно, идёт другой разговор."
            }
        }
    }

    @ObservationIgnored private var pending: (UUID, Member, Bool)?

    private func beginOutgoing(_ uuid: UUID, _ member: Member, video: Bool) {
        Task {
            do {
                guard let services else { throw MatrixError.notReady }
                let (matrix, gate) = try await services()
                guard try await !matrix.hasChangedIdentity(member.userId) else { throw MatrixError.untrustedIdentity(member.displayName) }
                let call = Call(id: uuid.uuidString.lowercased(), uuid: uuid, peer: member.userId, name: member.displayName,
                                ownDevice: matrix.deviceID, direction: .outgoing, isVideo: video)
                current = call
                call.servers = Task { try await gate.iceServers() }
                let media = try await prepareMedia(call)
                if video { await setCamera(true, call) }
                let sdp = try await media.makeOffer(restart: false)
                _ = try await gate.startCall(id: call.id, to: member.userId, video: video)
                // Сервер уже будит телефон собеседника, а мы тем временем готовим общий чат. Без него вызов новому человеку не дошёл бы.
                try await matrix.prepareCall(with: member.userId)
                guard !call.machine.isEnded else { return }
                try await send(.offer(sdp: sdp, video: call.isCameraOn, restart: false), call)
                provider.reportOutgoingCall(with: uuid, startedConnectingAt: nil)
                monitor(call)
            } catch {
                notice = error.userText
                if let call = current, call.uuid == uuid { feed(.localFailure, call) } else {
                    // Звонок не дошёл до экрана, но попытка была: она нужна в истории, чтобы перезвонить.
                    remember(.init(id: uuid.uuidString.lowercased(), peer: member.userId, direction: .outgoing, startedAt: .now, duration: nil, reason: .failed, isVideo: video))
                    provider.reportCall(with: uuid, endedAt: nil, reason: .failed)
                }
            }
        }
    }

    // MARK: Входящий

    /// Вызывается и из VoIP push, и из синхронизации открытого приложения: кто успеет первым.
    private func ring(id: String, from: String, video: Bool, completion: @escaping () -> Void = {}) {
        let uuid = UUID(uuidString: id) ?? UUID()
        let name = SharedStore.names[from] ?? "Рядом"
        let update = CXCallUpdate()
        update.remoteHandle = CXHandle(type: .generic, value: name)
        update.localizedCallerName = name
        update.hasVideo = video
        update.supportsHolding = false
        update.supportsGrouping = false
        update.supportsDTMF = false

        // iOS требует показать звонок на каждый VoIP push, даже если он уже завершён.
        let isNew = current == nil && !finished.contains(id)
        let isKnown = current?.id == id
        if isNew {
            let device = (try? SharedStore.loadSession())?.deviceID ?? ""
            current = Call(id: id, uuid: uuid, peer: from, name: name, ownDevice: device, direction: .incoming, isVideo: video)
        }
        provider.reportNewIncomingCall(with: uuid, update: update) { [weak self] error in
            Task { @MainActor in
                defer { completion() }
                guard let self else { return }
                if isNew, let call = self.current, call.id == id {
                    if error != nil { self.feed(.localFailure, call) } else { self.attach(call) } // например, режим «Не беспокоить»
                } else if !isKnown, error == nil {
                    self.provider.reportCall(with: uuid, endedAt: nil, reason: .unanswered)
                }
            }
        }
    }

    private func attach(_ call: Call) {
        for (signal, sender) in early.removeValue(forKey: call.id) ?? [] { feed(.signal(signal, sender), call) }
        let task = Task {
            do {
                guard let services else { throw MatrixError.notReady }
                let (matrix, gate) = try await services()
                guard try await !matrix.hasChangedIdentity(call.peer) else { throw MatrixError.untrustedIdentity(call.name) }
                call.servers = Task { try await gate.iceServers() }
                monitor(call)
            } catch {
                notice = error.userText
                feed(.localFailure, call)
            }
        }
        call.tasks.append(task)
    }

    func receive(_ signal: CallSignal, from sender: SignalSender) {
        if let call = current, call.id == signal.callID { return feed(.signal(signal, sender), call) }
        guard !finished.contains(signal.callID), sender.isTrusted else { return }
        guard abs(signal.sentAt.timeIntervalSince(ServerClock.now)) < 90 else { return } // старый сигнал после долгого отсутствия сети
        early[signal.callID, default: []].append((signal, sender))
        guard case let .offer(_, video, _) = signal.body else { return }
        Task {
            // Сервер подтверждает, что вызов ещё идёт и адресован нам.
            guard let (matrix, gate) = try await services?(), await whoIs?(sender.userID) == true else {
                early[signal.callID] = nil
                return
            }
            let record = try await gate.waitCall(id: signal.callID, known: .ended)
            guard record.state == .ringing, record.from == sender.userID, record.to == matrix.userID else { return }
            if let call = current, call.direction == .outgoing, call.peer == sender.userID, call.machine.phase == .ringing {
                // Двое набрали друг друга одновременно: остаётся звонок с меньшим номером.
                guard signal.callID < call.id else { return }
                feed(.userEnded, call)
            }
            if current == nil { ring(id: signal.callID, from: sender.userID, video: video) }
        }
    }

    // MARK: Общая часть

    private func prepareMedia(_ call: Call) async throws -> CallMedia {
        if let media = call.media { return media }
        // Без адресов TURN звонок ещё возможен внутри одной сети, но не стоит обещать связь.
        guard let servers = try await call.servers?.value, let media = CallMedia(servers: servers) else { throw MatrixError.notReady }
        if let ready = call.media { return ready }
        media.isMuted = call.isMuted
        media.onCandidate = { [weak self, weak call] candidate in
            Task { @MainActor in
                guard let self, let call else { return }
                call.outbox.append(candidate)
                self.flushCandidates(call)
            }
        }
        media.onState = { [weak self, weak call] state in
            Task { @MainActor in
                guard let self, let call else { return }
                switch state {
                case .connected: self.feed(.mediaConnected, call)
                case .disconnected: self.feed(.mediaDisconnected, call)
                case .failed: self.feed(.mediaFailed, call)
                }
            }
        }
        call.media = media
        call.ownVideo = media.ownVideo
        return media
    }

    // MARK: Камера

    private func setCamera(_ on: Bool, _ call: Call) async {
        do {
            try await call.media?.setCamera(on: on)
            call.isCameraOn = on
            if on { preferSpeaker(call) }
        } catch {
            call.isCameraOn = false
            call.hint = "Камера не включилась"
        }
    }

    private func tellCamera(_ on: Bool, _ call: Call) {
        let previous = call.chain
        call.chain = Task {
            await previous?.value
            for delay in [0.0, 1, 3] {
                try? await Task.sleep(for: .seconds(delay))
                if call.machine.isEnded { return }
                if (try? await send(.camera(on: on), call)) != nil { return }
            }
        }
    }

    func toggleCamera() {
        guard let call = current, call.canVideo || call.isCameraOn else { return }
        Task {
            let on = !call.isCameraOn
            if on, await !AVCaptureDevice.requestAccess(for: .video) {
                call.hint = "Камера запрещена. Включите её в настройках после разговора." // смена разрешения закрывает приложение и оборвала бы звонок
                return
            }
            guard !call.machine.isEnded else { return }
            call.hint = nil
            await setCamera(on, call)
            tellCamera(call.isCameraOn, call)
        }
    }

    func flipCamera() {
        guard let call = current, let media = call.media else { return }
        Task {
            try? await media.flipCamera()
            call.isFront = media.isFront
        }
    }

    /// С камерой телефон держат перед собой, поэтому звук идёт в динамик, если нет наушников.
    private func preferSpeaker(_ call: Call) {
        guard !call.isSpeaker, AVAudioSession.sharedInstance().currentRoute.outputs.contains(where: { $0.portType == .builtInReceiver }) else { return }
        toggleSpeaker()
    }

    /// После обмена описаниями видно, умеет ли собеседник видео.
    private func settleVideo(_ call: Call) async {
        guard let media = call.media else { return }
        call.canVideo = media.canVideo
        call.peerVideo = media.peerVideo
        if !call.canVideo, call.isCameraOn {
            await setCamera(false, call)
            call.hint = "У собеседника версия без видео"
        }
    }

    /// Кандидаты копятся четверть секунды и уходят одним сообщением.
    private func flushCandidates(_ call: Call) {
        guard call.outbox.count == 1 else { return }
        call.tasks.append(Task {
            try? await Task.sleep(for: .milliseconds(250))
            let batch = call.outbox
            call.outbox = []
            guard !batch.isEmpty, !call.machine.isEnded else { return }
            for delay in [0.0, 1, 3] {
                try? await Task.sleep(for: .seconds(delay))
                if (try? await send(.candidates(batch), call)) != nil { return }
            }
        })
    }

    private func send(_ body: CallSignal.Body, _ call: Call) async throws {
        guard let (matrix, _) = try await services?() else { throw MatrixError.notReady }
        try await matrix.send(.init(callID: call.id, device: matrix.deviceID, body: body), to: call.peer, device: call.machine.peerDevice)
    }

    /// Следит за состоянием вызова на сервере: отмена, ответ на другом телефоне, отбой.
    private func monitor(_ call: Call) {
        call.tasks.append(Task {
            var known = CallRecord.State.ringing
            while !Task.isCancelled, !call.machine.isEnded {
                do {
                    guard let (_, gate) = try await services?() else { return }
                    let record = try await gate.waitCall(id: call.id, known: known)
                    known = record.state
                    feed(.server(record), call)
                } catch let error as GateError where error.code == "not_found" {
                    if call.machine.phase == .ringing { feed(.localFailure, call) }
                    return
                } catch { try? await Task.sleep(for: .seconds(2)) }
            }
        })
    }

    private func feed(_ input: CallMachine.Input, _ call: Call) {
        let effects = call.machine.handle(input)
        guard !effects.isEmpty else { return }
        // Действия выполняются строго по порядку, иначе ICE-кандидат может обогнать SDP.
        let previous = call.chain
        call.chain = Task {
            await previous?.value
            for effect in effects { await run(effect, call) }
        }
        for case let .finish(reason) in effects { finish(call, reason) }
    }

    private func run(_ effect: CallMachine.Effect, _ call: Call) async {
        do {
            switch effect {
            case let .applyOffer(sdp):
                let answer = try await prepareMedia(call).accept(offer: sdp)
                try await send(.answer(sdp: answer), call)
                let isFirst = call.peerVideo == nil
                await settleVideo(call)
                if isFirst, call.machine.offersVideo, call.canVideo {
                    if await AVCaptureDevice.requestAccess(for: .video) { await setCamera(true, call) }
                    tellCamera(call.isCameraOn, call)
                }
            case let .applyAnswer(sdp):
                try await call.media?.accept(answer: sdp)
                await settleVideo(call)
            case let .peerCamera(on): call.isPeerCameraOn = on
            case let .addCandidates(list): call.media?.add(list)
            case .claimAnswer:
                guard let (_, gate) = try await services?() else { throw MatrixError.notReady }
                do { try await gate.answerCall(id: call.id) } catch let error as GateError where error.code == "state" {
                    feed(.server(try await gate.waitCall(id: call.id, known: .ringing)), call)
                }
            case .sendHangup: try? await send(.hangup, call)
            case let .reportServer(action):
                guard let (_, gate) = try? await services?() else { return }
                switch action {
                case .decline: _ = try? await gate.declineCall(id: call.id)
                case .end: _ = try? await gate.endCall(id: call.id)
                }
            case .restartICE:
                guard let media = call.media else { return }
                let sdp = try await media.makeOffer(restart: true)
                try await send(.offer(sdp: sdp, video: call.isCameraOn, restart: true), call)
            case .startReconnectTimer:
                call.reconnect?.cancel()
                call.reconnect = Task {
                    // Пока сеть не вернулась, звонящий повторяет попытку.
                    for _ in 0 ..< 4 {
                        try? await Task.sleep(for: .seconds(10))
                        if Task.isCancelled { return }
                        if call.machine.phase == .reconnecting { feed(.mediaFailed, call) }
                    }
                    feed(.reconnectTimeout, call)
                }
            case .cancelReconnectTimer: call.reconnect?.cancel()
            case .connected:
                ringback.stop()
                if call.connectedAt == nil {
                    call.connectedAt = Date()
                    if call.direction == .outgoing { provider.reportOutgoingCall(with: call.uuid, connectedAt: nil) }
                    UIImpactFeedbackGenerator(style: .soft).impactOccurred()
                }
            case .finish: break
            }
        } catch {
            guard !call.machine.isEnded else { return }
            if case .restartICE = effect { return } // сети ещё нет, попробуем снова по таймеру
            notice = error.userText
            feed(.localFailure, call)
        }
    }

    private func remember(_ item: CallHistoryItem) {
        history = Array(([item] + history).prefix(500))
        SharedStore.write(history, "calls.json")
    }

    private func finish(_ call: Call, _ reason: CallMachine.EndReason) {
        ringback.stop()
        call.reconnect?.cancel()
        call.tasks.forEach { $0.cancel() }
        call.media?.close()
        finished = (finished + [call.id]).suffix(50)
        early[call.id] = nil
        let ended: CXCallEndedReason? = switch reason {
        case .local: nil // об этом CallKit уже знает
        case .remote: .remoteEnded
        case .declined: .declinedElsewhere
        case .missed: .unanswered
        case .elsewhere: .answeredElsewhere
        case .failed, .insecure: .failed
        }
        if let ended { provider.reportCall(with: call.uuid, endedAt: nil, reason: ended) }
        remember(.init(id: call.id, peer: call.peer, direction: call.direction, startedAt: call.startedAt,
                       duration: call.connectedAt.map { Date().timeIntervalSince($0) }, reason: reason, isVideo: call.isVideo))
        if current === call {
            // Полторы секунды экран объясняет, чем закончился разговор.
            Task {
                try? await Task.sleep(for: .seconds(reason == .local ? 0.2 : 1.5))
                if current === call { current = nil }
                if current == nil { onIdle?() }
            }
        }
    }

    // MARK: Кнопки на экране звонка

    /// Разговор заканчивается сразу. CallKit узнаёт об этом следом: ждать его ответа нельзя, он бывает занят.
    func hangUp() {
        guard let call = current, !call.machine.isEnded else { return }
        feed(.userEnded, call)
        controller.request(CXTransaction(action: CXEndCallAction(call: call.uuid))) { [provider] error in
            if error != nil { provider.reportCall(with: call.uuid, endedAt: nil, reason: .remoteEnded) }
        }
    }

    /// Микрофон тоже выключается сразу, не дожидаясь CallKit.
    func toggleMute() {
        guard let call = current else { return }
        setMuted(!call.isMuted, call)
        controller.request(CXTransaction(action: CXSetMutedCallAction(call: call.uuid, muted: call.isMuted))) { _ in }
    }

    private func setMuted(_ on: Bool, _ call: Call) {
        call.isMuted = on
        call.media?.isMuted = on
    }

    func toggleSpeaker() {
        guard let call = current else { return }
        call.isSpeaker.toggle()
        let audio = RTCAudioSession.sharedInstance()
        audio.lockForConfiguration()
        try? audio.overrideOutputAudioPort(call.isSpeaker ? .speaker : .none)
        audio.unlockForConfiguration()
    }

    #if DEBUG
    func showDemo(_ items: [CallHistoryItem]) { history = items }

    func startDemo(to member: Member, video: Bool = false, demoVideo: RTCVideoTrack? = nil) {
        let call = Call(id: "demo", uuid: UUID(), peer: member.userId, name: member.displayName, ownDevice: "demo", direction: .outgoing, isVideo: video)
        call.canVideo = video
        if let demoVideo {
            call.peerVideo = demoVideo
            call.isPeerCameraOn = true
            call.connectedAt = .now
        }
        current = call
    }
    #endif

    func clearHistory() {
        history = []
        SharedStore.write(history, "calls.json")
    }
}

extension CallMachine.EndReason {
    var title: String {
        switch self {
        case .local, .remote: "Звонок завершён"
        case .declined: "Не может ответить"
        case .missed: "Нет ответа"
        case .elsewhere: "Ответили на другом телефоне"
        case .failed: "Связь не установилась"
        case .insecure: "Звонок остановлен: не подтверждён ключ"
        }
    }
}

// CallKit и PushKit вызывают эти методы на главной очереди, как указано при создании.
extension CallCenter: CXProviderDelegate {
    nonisolated func providerDidReset(_: CXProvider) {
        MainActor.assumeIsolated { if let call = current { feed(.localFailure, call) } }
    }

    nonisolated func provider(_: CXProvider, perform action: CXStartCallAction) {
        MainActor.assumeIsolated {
            guard let (uuid, member, video) = pending, uuid == action.callUUID else { return action.fail() }
            pending = nil
            configureAudio()
            action.fulfill()
            beginOutgoing(uuid, member, video: video)
        }
    }

    nonisolated func provider(_: CXProvider, perform action: CXAnswerCallAction) {
        MainActor.assumeIsolated {
            guard let call = current, call.uuid == action.callUUID else { return action.fail() }
            configureAudio()
            action.fulfill()
            feed(.userAnswered, call)
        }
    }

    nonisolated func provider(_: CXProvider, perform action: CXEndCallAction) {
        MainActor.assumeIsolated {
            if let call = current, call.uuid == action.callUUID { feed(.userEnded, call) }
            action.fulfill()
        }
    }

    nonisolated func provider(_: CXProvider, perform action: CXSetMutedCallAction) {
        MainActor.assumeIsolated {
            guard let call = current, call.uuid == action.callUUID else { return action.fail() }
            setMuted(action.isMuted, call)
            action.fulfill()
        }
    }

    nonisolated func provider(_: CXProvider, didActivate session: AVAudioSession) {
        MainActor.assumeIsolated {
            let audio = RTCAudioSession.sharedInstance()
            audio.audioSessionDidActivate(session)
            audio.isAudioEnabled = true
            if let call = current, call.direction == .outgoing, call.connectedAt == nil { ringback.start() }
            if let call = current, call.isCameraOn { preferSpeaker(call) }
        }
    }

    nonisolated func provider(_: CXProvider, didDeactivate session: AVAudioSession) {
        MainActor.assumeIsolated {
            let audio = RTCAudioSession.sharedInstance()
            audio.isAudioEnabled = false
            audio.audioSessionDidDeactivate(session)
        }
    }

    @MainActor private func configureAudio() {
        let audio = RTCAudioSession.sharedInstance()
        audio.lockForConfiguration()
        defer { audio.unlockForConfiguration() }
        try? audio.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetoothHFP, .allowBluetoothA2DP])
    }
}

#if !FREE_SIGNING
extension CallCenter: PKPushRegistryDelegate {
    nonisolated func pushRegistry(_: PKPushRegistry, didUpdate credentials: PKPushCredentials, for _: PKPushType) {
        let token = credentials.token.map { String(format: "%02x", $0) }.joined()
        MainActor.assumeIsolated {
            voipToken = token
            hasVoIPToken = true
            Task { try? await uploadVoIPToken() }
        }
    }

    nonisolated func pushRegistry(_: PKPushRegistry, didInvalidatePushTokenFor _: PKPushType) {
        MainActor.assumeIsolated {
            voipToken = nil
            hasVoIPToken = false
        }
    }

    nonisolated func pushRegistry(_: PKPushRegistry, didReceiveIncomingPushWith payload: PKPushPayload, for _: PKPushType,
                                  completion: @escaping () -> Void) {
        let id = payload.dictionaryPayload["call_id"] as? String ?? UUID().uuidString.lowercased()
        let from = payload.dictionaryPayload["from"] as? String ?? ""
        let video = payload.dictionaryPayload["video"] as? Bool ?? false
        MainActor.assumeIsolated { ring(id: id, from: from, video: video, completion: completion) }
    }
}
#endif
