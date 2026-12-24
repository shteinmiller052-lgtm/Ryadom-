import AVFoundation
import Observation
import RyadomMatrix
import SwiftUI
import UIKit

// Голосовые сообщения: запись, волна и прослушивание. Поведение такое же, как на Android.

/// Звук вне звонков. Во время звонка сессией распоряжается CallKit, и трогать её нельзя.
@MainActor
enum VoiceAudio {
    static var isCalling: () -> Bool = { false }

    static func open(_ category: AVAudioSession.Category, _ options: AVAudioSession.CategoryOptions = []) throws {
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(category, mode: .default, options: options)
        if category == .playAndRecord { try? session.setAllowHapticsAndSystemSoundsDuringRecording(true) }
        try session.setActive(true)
    }

    /// Музыка, которая играла до голосового, продолжится.
    static func close() {
        guard !isCalling() else { return }
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    static func clock(_ time: TimeInterval) -> String {
        let seconds = max(0, Int(time))
        return String(format: "%d:%02d", seconds / 60, seconds % 60)
    }
}

// MARK: Запись

/// Запись одного чата. Прерванная звонком или уходом из чата остаётся в поле ввода, пока её не отправят или не удалят.
@MainActor @Observable
final class VoiceRecorder {
    enum State { case idle, holding, locked, stopped }

    static let shortest: TimeInterval = 1, longest: TimeInterval = 15 * 60
    private static var all: [String: VoiceRecorder] = [:]
    static func of(_ room: String) -> VoiceRecorder {
        if let known = all[room] { return known }
        let new = VoiceRecorder()
        all[room] = new
        return new
    }

    static func wipe() {
        all.values.forEach { $0.discard() }
        all = [:]
    }

    private(set) var state = State.idle
    private(set) var duration: TimeInterval = 0
    private(set) var levels: [Float] = []
    private(set) var file: URL?
    @ObservationIgnored private var recorder: AVAudioRecorder?
    @ObservationIgnored private var ticking: Task<Void, Never>?
    @ObservationIgnored private var watchers: [NSObjectProtocol] = []

    var isRecording: Bool { state == .holding || state == .locked }

    func start() throws {
        guard state == .idle else { return }
        VoicePlayer.shared.stop()
        #if DEBUG
        if Demo.isOn { return begin(nil) }
        #endif
        try VoiceAudio.open(.playAndRecord, [.defaultToSpeaker, .allowBluetoothHFP])
        let file = try MediaPrep.place("Голосовое сообщение.m4a")
        let recorder = try AVAudioRecorder(url: file, settings: [
            AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 44100, AVNumberOfChannelsKey: 1, AVEncoderBitRateKey: 48000,
        ])
        recorder.isMeteringEnabled = true
        guard recorder.record() else {
            try? FileManager.default.removeItem(at: file.deletingLastPathComponent())
            VoiceAudio.close()
            throw MediaPrep.Problem.voice
        }
        self.file = file
        begin(recorder)
    }

    private func begin(_ recorder: AVAudioRecorder?) {
        self.recorder = recorder
        duration = 0
        levels = []
        state = .holding
        UIApplication.shared.isIdleTimerDisabled = true
        for name in [AVAudioSession.interruptionNotification, UIApplication.didEnterBackgroundNotification] {
            watchers.append(NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.stop() }
            })
        }
        ticking = Task { [weak self] in
            let start = Date()
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(50))
                guard let self, !Task.isCancelled, isRecording else { return }
                if let recorder {
                    recorder.updateMeters()
                    duration = recorder.currentTime
                    // Тишина около -50 дБ, речь вблизи телефона от -25 до 0.
                    levels.append(min(max((recorder.averagePower(forChannel: 0) + 50) / 50, 0), 1))
                } else {
                    duration = Date().timeIntervalSince(start)
                    levels.append(Float.random(in: 0.1 ... 1))
                }
                if duration >= Self.longest { stop() }
            }
        }
    }

    func lock() { if state == .holding { state = .locked } }

    /// Запись закончена, но не отправлена: её можно прослушать.
    func stop() {
        guard isRecording else { return }
        finish()
        if duration < Self.shortest { discard() } else { state = .stopped }
    }

    private func finish() {
        ticking?.cancel()
        ticking = nil
        if let recorder {
            if recorder.isRecording { duration = recorder.currentTime }
            recorder.stop()
        }
        recorder = nil
        watchers.forEach { NotificationCenter.default.removeObserver($0) }
        watchers = []
        UIApplication.shared.isIdleTimerDisabled = false
        VoiceAudio.close()
    }

    func discard() {
        if isRecording { finish() }
        VoicePlayer.shared.stop()
        if let file { try? FileManager.default.removeItem(at: file.deletingLastPathComponent()) }
        clear()
    }

    private func clear() {
        file = nil
        levels = []
        duration = 0
        state = .idle
    }

    /// Готовое к отправке. `nil`, если получилось короче секунды.
    func take() -> Outgoing? {
        stop()
        guard state == .stopped else { return nil }
        VoicePlayer.shared.stop()
        defer { clear() }
        return file.map { .voice($0, duration: duration, levels: levels) }
    }
}

// MARK: Прослушивание

/// Одно голосовое на всё приложение: новое останавливает прежнее.
@MainActor @Observable
final class VoicePlayer: NSObject, AVAudioPlayerDelegate {
    static let shared = VoicePlayer()

    private(set) var id: String?
    private(set) var isPlaying = false
    private(set) var time: TimeInterval = 0
    private(set) var rate: Float = 1
    /// Голосовое, которое стоит в переписке сразу за данным. Оно включится само.
    @ObservationIgnored var next: ((String) -> (id: String, item: Attachment)?)?
    @ObservationIgnored private var player: AVAudioPlayer?
    @ObservationIgnored private var ticking: Task<Void, Never>?
    @ObservationIgnored private var request = 0

    override private init() {
        super.init()
        let center = NotificationCenter.default
        center.addObserver(forName: UIDevice.proximityStateDidChangeNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.follow(ear: UIDevice.current.proximityState) }
        }
        center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { if self?.isPlaying == true { self?.pause() } }
        }
        center.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main) { [weak self] note in
            let reason = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
            // Наушники вынули: вслух голосовое не продолжаем.
            MainActor.assumeIsolated { if reason == AVAudioSession.RouteChangeReason.oldDeviceUnavailable.rawValue, self?.isPlaying == true { self?.pause() } }
        }
    }

    /// Включает, ставит на паузу или продолжает.
    func toggle(_ id: String, _ item: Attachment) async throws {
        if self.id == id, player != nil { return isPlaying ? pause() : try resume() }
        stop()
        let mine = request
        guard let file = try await MediaStore.shared.file(item), mine == request else { return } // пока скачивали, включили другое
        try play(file, id)
    }

    func toggle(_ id: String, file: URL) throws {
        if self.id == id, player != nil { return isPlaying ? pause() : try resume() }
        stop()
        try play(file, id)
    }

    private func play(_ file: URL, _ id: String) throws {
        guard !VoiceAudio.isCalling() else { return }
        let player = try AVAudioPlayer(contentsOf: file)
        player.delegate = self
        player.enableRate = true
        self.player = player
        self.id = id
        time = 0
        do { try resume() } catch {
            stop()
            throw error
        }
    }

    private func resume() throws {
        guard let player, !VoiceAudio.isCalling() else { return }
        try VoiceAudio.open(.playback)
        player.rate = rate
        guard player.play() else { throw MediaPrep.Problem.unreadable }
        isPlaying = true
        UIDevice.current.isProximityMonitoringEnabled = true
        ticking?.cancel()
        ticking = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(50))
                guard let self, !Task.isCancelled, let player = self.player else { return }
                time = player.currentTime
            }
        }
    }

    func pause() {
        player?.pause()
        halt()
    }

    private func halt() {
        ticking?.cancel()
        ticking = nil
        guard isPlaying else { return }
        isPlaying = false
        UIDevice.current.isProximityMonitoringEnabled = false
        VoiceAudio.close()
    }

    func stop() {
        request += 1
        player?.stop()
        player = nil
        halt()
        id = nil
        time = 0
    }

    func seek(_ id: String, to part: Double) {
        guard self.id == id, let player else { return }
        player.currentTime = min(max(part, 0), 1) * player.duration
        time = player.currentTime
    }

    func changeRate() {
        rate = rate == 1 ? 1.5 : rate == 1.5 ? 2 : 1
        player?.rate = rate
    }

    /// Телефон поднесли к уху: звук идёт в разговорный динамик, а не вслух.
    private func follow(ear isNear: Bool) {
        guard isPlaying, let player, !VoiceAudio.isCalling() else { return }
        let outputs = AVAudioSession.sharedInstance().currentRoute.outputs.map(\.portType)
        guard outputs.allSatisfy({ $0 == .builtInSpeaker || $0 == .builtInReceiver }) else { return } // в наушниках ничего не меняем
        try? VoiceAudio.open(isNear ? .playAndRecord : .playback)
        player.play() // смена выхода ставит звук на паузу
    }

    nonisolated func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully _: Bool) {
        Task { @MainActor in
            guard self.player === player, let id = self.id else { return }
            let following = self.next?(id)
            self.stop()
            if let following { try? await self.toggle(following.id, following.item) }
        }
    }
}

// MARK: Вид

/// Столбики громкости. Прослушанное закрашено.
struct Waveform: View {
    let levels: [Float]
    var part: Double = 0
    var color = Color.deep
    var rest = Color.dim.opacity(0.55)

    var body: some View {
        Canvas { context, size in
            let step: CGFloat = 5, count = max(1, Int((size.width + 2) / step))
            let source = levels.isEmpty ? [0] : Outgoing.squeeze(levels, to: count)
            for i in 0 ..< count {
                let level = CGFloat(source[min(i * source.count / count, source.count - 1)])
                let height = max(3, size.height * level)
                let bar = CGRect(x: CGFloat(i) * step, y: (size.height - height) / 2, width: 3, height: height)
                context.fill(Path(roundedRect: bar, cornerRadius: 1.5), with: .color(Double(i) / Double(count) < part ? color : rest))
            }
        }
        .accessibilityHidden(true)
    }
}

/// Голосовое внутри пузыря.
struct VoiceView: View {
    @Environment(AppModel.self) private var model
    let message: ChatMessage
    let item: Attachment
    private var player: VoicePlayer { .shared }
    private var isMine: Bool { player.id == message.id }
    private var progress: Double? { message.status == .sending ? message.progress ?? 0 : MediaStore.shared.downloads[item.id] }

    var body: some View {
        let length = item.duration ?? 0
        HStack(spacing: 11) {
            Button(action: toggle) {
                ZStack {
                    Circle().fill(Color.deep)
                    if let progress { ProgressRing(part: progress).padding(6) } else {
                        Image(systemName: isMine && player.isPlaying ? "pause.fill" : "play.fill").font(.system(size: 19)).foregroundStyle(.white)
                    }
                }
                .frame(width: 44, height: 44)
            }
            .buttonStyle(PressButton())
            .accessibilityLabel(isMine && player.isPlaying ? "Пауза" : "Слушать голосовое сообщение")
            .accessibilityValue(VoiceAudio.clock(length))
            VStack(alignment: .leading, spacing: 3) {
                GeometryReader { place in
                    Waveform(levels: item.waveform, part: isMine && length > 0 ? player.time / length : 0)
                        .contentShape(Rectangle())
                        .onTapGesture { point in if isMine { player.seek(message.id, to: point.x / place.size.width) } else { toggle() } }
                }
                .frame(height: 24)
                HStack(spacing: 8) {
                    Text(VoiceAudio.clock(isMine ? player.time : length)).font(.footnote.monospacedDigit()).foregroundStyle(message.isOwn ? Color.bubbleOwnDim : .dim)
                    if isMine {
                        Button { player.changeRate() } label: {
                            Text(player.rate == 1 ? "1×" : player.rate == 1.5 ? "1,5×" : "2×").font(.footnote.weight(.semibold)).foregroundStyle(Color.link)
                                .padding(.horizontal, 8).padding(.vertical, 1).background(Color.highlight, in: Capsule())
                                .padding(.vertical, 6).padding(.horizontal, 4).contentShape(Rectangle())
                        }
                        .buttonStyle(.plain).padding(.vertical, -6)
                        .accessibilityLabel("Скорость")
                    }
                }
            }
        }
        .frame(width: 236)
        .padding(.bottom, 2)
    }

    private func toggle() {
        guard message.eventID != nil else { return }
        Task { do { try await player.toggle(message.id, item) } catch { model.alert = error.userText } }
    }
}

/// То, что стоит вместо поля ввода, пока идёт запись или пока она не отправлена.
struct RecordingBar: View {
    @Environment(\.accessibilityReduceMotion) private var still
    @Environment(AppModel.self) private var model
    let recorder: VoiceRecorder
    /// Насколько палец сдвинут влево.
    let shift: CGFloat
    private var player: VoicePlayer { .shared }
    private static let draft = "draft"

    var body: some View {
        HStack(spacing: 6) {
            switch recorder.state {
            case .idle: EmptyView()
            case .holding:
                dot.padding(.leading, 12)
                time
                Spacer(minLength: 0)
                Label("Влево, чтобы отменить", systemImage: "chevron.left").font(.footnote).foregroundStyle(Color.dim).lineLimit(1).minimumScaleFactor(0.8)
                    .offset(x: max(shift, -80) / 2).opacity(1 + max(shift, -110) / 140)
                Spacer(minLength: 0)
            case .locked:
                trash
                dot
                time
                Waveform(levels: Array(recorder.levels.suffix(40)), color: .deep, rest: .deep).frame(height: 24)
                button("stop.fill", "Остановить запись") { recorder.stop() }
            case .stopped:
                trash
                button(player.id == Self.draft && player.isPlaying ? "pause.fill" : "play.fill", "Прослушать") {
                    guard let file = recorder.file else { return }
                    do { try player.toggle(Self.draft, file: file) } catch { model.alert = error.userText }
                }
                Waveform(levels: recorder.levels, part: player.id == Self.draft ? player.time / max(recorder.duration, 0.1) : 0).frame(height: 24)
                time.padding(.trailing, 8)
            }
        }
        .frame(maxWidth: .infinity, minHeight: 44)
    }

    private var time: some View {
        Text(VoiceAudio.clock(recorder.duration)).font(.callout.monospacedDigit()).foregroundStyle(Color.ink).fixedSize().accessibilityLabel("Записано \(VoiceAudio.clock(recorder.duration))")
    }

    private var dot: some View {
        Circle().fill(Color.danger).frame(width: 10, height: 10).opacity(still || Int(recorder.duration * 2).isMultiple(of: 2) ? 1 : 0.25).accessibilityHidden(true)
    }

    private var trash: some View { button("trash", "Удалить запись", tint: .danger) { recorder.discard() } }

    private func button(_ icon: String, _ title: String, tint: Color = .link, _ run: @escaping () -> Void) -> some View {
        Button(action: run) { Image(systemName: icon).font(.system(size: 19)).foregroundStyle(tint).frame(width: 44, height: 44) }
            .buttonStyle(PressButton()).accessibilityLabel(title)
    }
}

/// Микрофон на месте кнопки отправки. Удержание пишет и отправляет, короткое касание закрепляет запись.
struct MicButton: View {
    @Environment(\.accessibilityReduceMotion) private var still
    @Environment(AppModel.self) private var model
    let recorder: VoiceRecorder
    @Binding var shift: CGFloat
    let send: () -> Void
    @GestureState private var isPressed = false
    @State private var pressedAt = Date.distantPast
    @State private var haptic = 0

    private static let cancelAt: CGFloat = -110, lockAt: CGFloat = -70, tap: TimeInterval = 0.45
    private var isHolding: Bool { recorder.state == .holding }

    var body: some View {
        Image(systemName: "mic").font(.system(size: 20)).foregroundStyle(isHolding ? .white : Color.link)
            .frame(width: 44, height: 44)
            .background(isHolding ? Color.danger : .clear, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
            .scaleEffect(isHolding && !still ? 1.25 : 1)
            .animation(still ? nil : .snappy(duration: 0.18), value: isHolding)
            .overlay(alignment: .top) {
                if isHolding {
                    Image(systemName: "lock").font(.footnote.weight(.semibold)).foregroundStyle(Color.dim)
                        .frame(width: 36, height: 36).background(Color.panel, in: Circle()).shadow(color: .black.opacity(0.12), radius: 4, y: 1)
                        .offset(y: -58).accessibilityHidden(true)
                }
            }
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0, coordinateSpace: .global)
                .updating($isPressed) { _, state, _ in state = true }
                .onChanged { value in
                    guard isHolding else { return }
                    shift = min(0, value.translation.width)
                    if value.translation.width < Self.cancelAt { recorder.discard(); haptic += 1 } else if value.translation.height < Self.lockAt { recorder.lock(); haptic += 1 }
                })
            // Отпускание видно и тогда, когда касание прервала система.
            .onChange(of: isPressed) { _, pressed in
                shift = 0
                if pressed { press() } else if isHolding {
                    if Date().timeIntervalSince(pressedAt) < Self.tap { recorder.lock() } else { send() }
                }
            }
            .sensoryFeedback(.impact, trigger: haptic)
            .accessibilityElement().accessibilityAddTraits(.isButton)
            .accessibilityLabel("Записать голосовое сообщение")
            .accessibilityAction {
                press()
                recorder.lock()
            }
    }

    private func press() {
        pressedAt = .now
        #if DEBUG
        if Demo.isOn { try? recorder.start(); return }
        #endif
        guard !VoiceAudio.isCalling() else { model.alert = "Сначала завершите звонок."; return }
        switch AVAudioApplication.shared.recordPermission {
        case .granted:
            do {
                try recorder.start()
                haptic += 1
            } catch { model.alert = error.userText }
        // Системный вопрос прерывает касание, поэтому после ответа кнопку нажимают ещё раз.
        case .undetermined: Task { _ = await AVAudioApplication.requestRecordPermission() }
        default:
            model.calls.isForbidden = true
            model.calls.notice = "Микрофон запрещён, и записать голосовое не получится. Включите его в настройках."
        }
    }
}
