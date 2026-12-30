import RyadomCore
import SwiftUI
import WebRTC

struct CallsScreen: View {
    @Environment(AppModel.self) private var model
    @State private var onlyMissed = false

    private var items: [CallHistoryItem] { model.calls.history.filter { !onlyMissed || $0.isMissed } }

    var body: some View {
        NavigationStack {
            List {
                if !model.calls.history.isEmpty {
                    Chips(items: [(false, "Все"), (true, "Пропущенные")], chosen: $onlyMissed).padding(.horizontal, 8).plainRow()
                }
                ForEach(items) { item in
                    Button {
                        model.callBack(item)
                    } label: { row(item) }
                        .buttonStyle(RowButton()).accessibilityHint("Позвонить").plainRow()
                }
            }
            .listStyle(.plain).clearList()
            .overlay {
                if items.isEmpty {
                    ContentUnavailableView {
                        Label(onlyMissed ? "Пропущенных нет" : "Звонков пока не было", systemImage: "phone").symbolVariant(.none)
                    } description: { Text("Позвонить можно из вкладки «Контакты» или из чата.") }
                }
            }
            .navigationTitle("Звонки").toolbarTitleDisplayMode(.inlineLarge)
        }
    }

    private func row(_ item: CallHistoryItem) -> some View {
        HStack(spacing: 12) {
            Avatar(name: model.name(of: item.peer), id: item.peer)
            VStack(alignment: .leading, spacing: 3) {
                Text(model.name(of: item.peer)).font(.callout.weight(.semibold)).foregroundStyle(item.isMissed ? Color.danger : .ink).lineLimit(1)
                HStack(spacing: 5) {
                    Image(systemName: item.direction == .outgoing ? "arrow.up.right" : "arrow.down.left").font(.caption)
                    Text(details(item)).font(.subheadline)
                }
                .foregroundStyle(Color.dim)
            }
            Spacer(minLength: 6)
            Text(item.startedAt.brief).font(.footnote.monospacedDigit()).foregroundStyle(Color.dim)
            Image(systemName: item.isVideo == true ? "video" : "phone").font(.system(size: 18)).foregroundStyle(Color.link).accessibilityHidden(true)
        }
        .padding(.vertical, 9)
        .accessibilityElement(children: .combine)
    }

    private func details(_ item: CallHistoryItem) -> String {
        if let duration = item.duration { return Duration.seconds(duration.rounded()).formatted(.time(pattern: .minuteSecond)) }
        return item.isMissed ? "Пропущенный" : item.reason.title
    }
}

/// Экран звонка всегда тёмный: так спокойнее глазам ночью и ухо не подсвечивается.
struct CallScreen: View {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityReduceMotion) private var still
    @Environment(\.accessibilityReduceTransparency) private var plain
    let call: CallCenter.Call
    @State private var hidesControls = false

    private var peerTrack: RTCVideoTrack? { call.peerTrack }
    private var ownTrack: RTCVideoTrack? { call.isCameraOn ? call.ownVideo : nil }
    /// Пока собеседника не видно, своя картинка занимает весь экран.
    private var isOwnLarge: Bool { peerTrack == nil && ownTrack != nil && call.connectedAt == nil }
    private var hasLargeVideo: Bool { peerTrack != nil || isOwnLarge }

    var body: some View {
        Group { if call.isSmall { CallPlate(call: call) } else { full } }
            .animation(still ? nil : .smooth(duration: 0.22), value: call.statusText)
            .animation(still ? nil : .smooth(duration: 0.22), value: hidesControls)
            .onChange(of: call.hasVideo, initial: true) { _, isVideo in
                // С видео телефон держат перед собой: экран не гаснет ни у уха, ни сам.
                UIDevice.current.isProximityMonitoringEnabled = !isVideo
                UIApplication.shared.isIdleTimerDisabled = isVideo
            }
            .onDisappear {
                UIDevice.current.isProximityMonitoringEnabled = false
                UIApplication.shared.isIdleTimerDisabled = false
            }
    }

    private var full: some View {
        ZStack {
            background
            if let track = peerTrack { VideoView(track: track).ignoresSafeArea().accessibilityLabel("Видео собеседника") }
            else if isOwnLarge, let track = ownTrack { VideoView(track: track, isMirrored: call.isFront).ignoresSafeArea().accessibilityLabel("Ваша камера") }
            if hasLargeVideo {
                // Подложка держит белый текст читаемым на светлой картинке.
                LinearGradient(stops: [.init(color: .black.opacity(0.55), location: 0), .init(color: .clear, location: 0.25),
                                       .init(color: .clear, location: 0.65), .init(color: .black.opacity(0.65), location: 1)], startPoint: .top, endPoint: .bottom)
                    .ignoresSafeArea().opacity(hidesControls ? 0 : 1).allowsHitTesting(false)
                Color.clear.contentShape(Rectangle()).ignoresSafeArea().onTapGesture { if peerTrack != nil { hidesControls.toggle() } }.accessibilityHidden(true)
            }
            VStack(spacing: 10) {
                if hasLargeVideo { title(29 * 0.75) } else {
                    Spacer()
                    PulsingAvatar(name: call.name, id: call.peer, isPulsing: call.machine.phase == .ringing).padding(.bottom, 16)
                    title(29)
                    Spacer()
                }
                Spacer()
                if let hint = call.hint {
                    Text(hint).font(.footnote).padding(.horizontal, 14).padding(.vertical, 8).background(.black.opacity(0.45), in: Capsule())
                }
                controls.padding(.bottom, 28)
            }
            .foregroundStyle(.white)
            .padding(.horizontal, 16).padding(.vertical, hasLargeVideo ? 8 : 24)
            .opacity(isHidden ? 0 : 1).allowsHitTesting(!isHidden)
            if !isOwnLarge, let track = ownTrack { small(track) }
            if !isHidden { shrink }
        }
    }

    /// Сворачивает звонок, чтобы читать и писать в чатах, не прерывая разговора.
    private var shrink: some View {
        Button { call.isSmall = true } label: {
            Image(systemName: "arrow.down.right.and.arrow.up.left").font(.system(size: 17, weight: .semibold)).foregroundStyle(.white)
                .frame(width: 44, height: 44).background(.white.opacity(0.18), in: Circle()).contentShape(Circle())
        }
        .buttonStyle(PressButton()).accessibilityLabel("Свернуть звонок")
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .padding(.leading, 14).padding(.top, 8)
    }

    private var isHidden: Bool { hidesControls && peerTrack != nil }

    @ViewBuilder private func title(_ size: CGFloat) -> some View {
        Text(call.name).font(.system(size: size, weight: .bold)).multilineTextAlignment(.center).minimumScaleFactor(0.7).lineLimit(2)
        if let start = call.connectedAt, call.machine.phase == .active {
            Text(start, style: .timer).font(.body.monospacedDigit())
        } else {
            Text(call.statusText).font(.body).multilineTextAlignment(.center)
        }
        Label("Сквозное шифрование", systemImage: "lock").symbolVariant(.none).font(.footnote).opacity(0.85)
    }

    private var controls: some View {
        HStack(alignment: .top, spacing: 8) {
            button("Микрофон", call.isMuted ? "mic.slash" : "mic", isOn: call.isMuted, hint: call.isMuted ? "Включить микрофон" : "Выключить микрофон") { model.calls.toggleMute() }
            if call.canVideo || call.isCameraOn {
                button("Камера", call.isCameraOn ? "video" : "video.slash", isOn: call.isCameraOn, hint: call.isCameraOn ? "Выключить камеру" : "Включить камеру") { model.calls.toggleCamera() }
            }
            button("Громко", "speaker.wave.2", isOn: call.isSpeaker, hint: call.isSpeaker ? "Выключить громкую связь" : "Включить громкую связь") { model.calls.toggleSpeaker() }
            button("Завершить", "phone.down", fill: .danger, hint: "Завершить звонок") { model.calls.hangUp() }
        }
    }

    /// Своя картинка в углу. Нажатие переключает камеру.
    private func small(_ track: RTCVideoTrack) -> some View {
        Button { model.calls.flipCamera() } label: {
            VideoView(track: track, isMirrored: call.isFront).allowsHitTesting(false)
                .frame(width: 108, height: 152)
                .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
                .overlay(alignment: .bottomTrailing) {
                    Image(systemName: "arrow.triangle.2.circlepath.camera").font(.footnote).foregroundStyle(.white)
                        .frame(width: 30, height: 30).background(.black.opacity(0.5), in: Circle()).padding(6)
                }
        }
        .buttonStyle(PressButton()).accessibilityLabel("Переключить камеру")
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
        .padding(.trailing, 14).padding(.top, isHidden ? 8 : 96)
    }

    private var background: some View {
        Color.hex(0x17212B)
            .overlay {
                if !plain, let photo = PhotoStore.shared.image(of: call.peer) {
                    Image(uiImage: photo).resizable().scaledToFill().blur(radius: 40, opaque: true).overlay(Color.black.opacity(0.5))
                }
            }
            .clipped()
            .ignoresSafeArea()
            .accessibilityHidden(true)
    }

    private func button(_ title: String, _ icon: String, isOn: Bool = false, fill: Color? = nil, hint: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 8) {
                Image(systemName: icon).font(.system(size: 24)).foregroundStyle(isOn ? Color.hex(0x111827) : .white)
                    .contentTransition(.symbolEffect(.replace))
                    .frame(width: 62, height: 62)
                    .background(fill ?? (isOn ? .white : .white.opacity(0.18)), in: RoundedRectangle(cornerRadius: 22, style: .continuous))
                Text(title).font(.footnote).lineLimit(1).minimumScaleFactor(0.7)
            }
            .frame(width: 80)
        }
        .buttonStyle(PressButton())
        .accessibilityLabel(hint)
    }
}

/// Картинка с камеры. Вертикальная заполняет экран, горизонтальная видна целиком.
struct VideoView: UIViewRepresentable {
    let track: RTCVideoTrack
    var isMirrored = false

    func makeUIView(context: Context) -> RTCMTLVideoView {
        let view = RTCMTLVideoView(frame: .zero)
        view.videoContentMode = .scaleAspectFill
        view.delegate = context.coordinator
        track.add(view)
        context.coordinator.track = track
        return view
    }

    func updateUIView(_ view: RTCMTLVideoView, context: Context) {
        view.transform = isMirrored ? CGAffineTransform(scaleX: -1, y: 1) : .identity
        guard context.coordinator.track !== track else { return }
        context.coordinator.track?.remove(view)
        track.add(view)
        context.coordinator.track = track
    }

    static func dismantleUIView(_ view: RTCMTLVideoView, coordinator: Coordinator) { coordinator.track?.remove(view) }
    func makeCoordinator() -> Coordinator { Coordinator() }

    final class Coordinator: NSObject, RTCVideoViewDelegate {
        var track: RTCVideoTrack?
        func videoView(_ view: any RTCVideoRenderer, didChangeVideoSize size: CGSize) {
            DispatchQueue.main.async { (view as? RTCMTLVideoView)?.videoContentMode = size.width > size.height ? .scaleAspectFit : .scaleAspectFill }
        }
    }
}

private struct PulsingAvatar: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let name: String
    let id: String
    let isPulsing: Bool
    @State private var phase = false

    var body: some View {
        Avatar(name: name, id: id, size: 150)
            .background {
                if isPulsing, !reduceMotion {
                    Circle().stroke(Color.accent, lineWidth: 2).scaleEffect(phase ? 1.45 : 1).opacity(phase ? 0 : 0.8)
                        .animation(.easeOut(duration: 1.8).repeatForever(autoreverses: false), value: phase)
                        .onAppear { phase = true }
                }
            }
    }
}
