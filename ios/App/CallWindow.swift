import AVKit
import SwiftUI
import WebRTC

/// Экран звонка в отдельном окне: он появляется поверх любых открытых листов и выше блокировки,
/// на вызов отвечают без Face ID. Свёрнутый звонок остаётся маленьким окном поверх приложения,
/// а видеозвонок при уходе из приложения переходит в системное окно «картинка в картинке».
@MainActor
final class CallWindow: NSObject {
    private let model: AppModel
    private var window: UIWindow?
    private var pip: CallPip?
    private var isSmall = false
    /// Куда человек перетащил свёрнутый звонок.
    private var spot: CGPoint?
    private lazy var drag = UIPanGestureRecognizer(target: self, action: #selector(dragged))

    init(_ model: AppModel) {
        self.model = model
        super.init()
        watch()
    }

    private func watch() {
        withObservationTracking {
            guard let call = model.calls.current else { return }
            _ = (call.isSmall, call.hasVideo, call.connectedAt, call.machine.isEnded)
        } onChange: { [weak self] in
            Task { @MainActor in
                self?.update()
                self?.watch()
            }
        }
    }

    /// Вызывается и при появлении интерфейса: звонок мог поднять приложение в фоне, когда сцены ещё нет.
    func update() {
        let fade = UIAccessibility.isReduceMotionEnabled ? 0 : 0.22
        guard let call = model.calls.current else {
            pip?.close()
            pip = nil
            guard let old = window else { return }
            window = nil
            UIView.animate(withDuration: fade) { old.alpha = 0 } completion: { _ in old.isHidden = true }
            return
        }
        if let window {
            place(window, call, duration: fade)
        } else if let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first {
            open(call, in: scene, fade: fade)
        }
        pip?.isAllowed = call.hasVideo && call.connectedAt != nil && !call.machine.isEnded
    }

    private func open(_ call: CallCenter.Call, in scene: UIWindowScene, fade: Double) {
        scene.windows.forEach { $0.endEditing(true) }
        let new = UIWindow(windowScene: scene)
        new.windowLevel = .normal + 1
        new.overrideUserInterfaceStyle = .dark
        let screen = UIHostingController(rootView: CallScreen(call: call).environment(model).environment(\.locale, .russian))
        screen.view.backgroundColor = UIColor(Color.hex(0x17212B)) // без чёрной вспышки до первого кадра
        new.rootViewController = screen
        new.layer.cornerCurve = .continuous
        new.addGestureRecognizer(drag)
        drag.isEnabled = false
        new.alpha = 0
        new.makeKeyAndVisible()
        UIView.animate(withDuration: fade) { new.alpha = 1 }
        window = new
        isSmall = false
        spot = nil
        pip = CallPip(source: screen.view, content: UIHostingController(rootView: PipContent(call: call).environment(\.locale, .russian)))
    }

    private func place(_ window: UIWindow, _ call: CallCenter.Call, duration: Double) {
        guard let scene = window.windowScene, isSmall != call.isSmall || call.isSmall else { return }
        let hasChanged = isSmall != call.isSmall
        isSmall = call.isSmall
        drag.isEnabled = isSmall
        let whole = scene.coordinateSpace.bounds
        let frame = isSmall ? settle(CGRect(origin: spot ?? CGPoint(x: whole.maxX, y: 0), size: CallPlate.size(hasVideo: call.hasVideo)), in: scene) : whole
        UIView.animate(withDuration: duration) {
            window.frame = frame
            window.layer.cornerRadius = self.isSmall ? 18 : 0
            window.layer.masksToBounds = self.isSmall
            window.layoutIfNeeded()
        }
        guard hasChanged else { return }
        if isSmall { scene.windows.first { $0 !== window && $0.windowLevel == .normal }?.makeKey() } else {
            scene.windows.forEach { $0.endEditing(true) }
            window.makeKey()
        }
    }

    /// Свёрнутый звонок прижимается к ближнему краю и не закрывает шапку и поле сообщения.
    private func settle(_ frame: CGRect, in scene: UIWindowScene) -> CGRect {
        let whole = scene.coordinateSpace.bounds
        let insets = scene.windows.first { $0.windowLevel == .normal }?.safeAreaInsets ?? .zero
        var frame = frame
        frame.origin.x = frame.midX < whole.midX ? 12 : whole.maxX - frame.width - 12
        frame.origin.y = min(max(frame.minY, insets.top + 60), whole.maxY - insets.bottom - 90 - frame.height)
        return frame
    }

    @objc private func dragged(_ pan: UIPanGestureRecognizer) {
        guard isSmall, let window, let scene = window.windowScene else { return }
        // Окно едет вместе с пальцем, поэтому сдвиг каждый раз считается заново.
        let shift = pan.translation(in: window)
        pan.setTranslation(.zero, in: window)
        window.frame = window.frame.offsetBy(dx: shift.x, dy: shift.y)
        guard pan.state == .ended || pan.state == .cancelled else { return }
        let frame = settle(window.frame, in: scene)
        spot = frame.origin
        UIView.animate(withDuration: UIAccessibility.isReduceMotionEnabled ? 0 : 0.3, delay: 0, usingSpringWithDamping: 0.85, initialSpringVelocity: 0) { window.frame = frame }
    }
}

/// Свёрнутый звонок. Нажатие возвращает на весь экран.
struct CallPlate: View {
    let call: CallCenter.Call

    static func size(hasVideo: Bool) -> CGSize { hasVideo ? CGSize(width: 116, height: 164) : CGSize(width: 212, height: 60) }

    var body: some View {
        Button { call.isSmall = false } label: {
            Group {
                if call.hasVideo { picture } else { line }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressButton())
        .foregroundStyle(.white)
        .ignoresSafeArea()
        .accessibilityLabel("Вернуться к звонку: \(call.name)")
    }

    private var picture: some View {
        ZStack(alignment: .bottom) {
            if let track = call.peerTrack { VideoView(track: track).allowsHitTesting(false) } else { Avatar(name: call.name, id: call.peer, size: 64).frame(maxHeight: .infinity) }
            time.font(.caption2.weight(.semibold).monospacedDigit()).padding(.horizontal, 8).padding(.vertical, 3).background(.black.opacity(0.5), in: Capsule()).padding(6)
        }
    }

    private var line: some View {
        HStack(spacing: 10) {
            Avatar(name: call.name, id: call.peer, size: 40)
            VStack(alignment: .leading, spacing: 1) {
                Text(call.name).font(.subheadline.weight(.semibold))
                time.font(.footnote.monospacedDigit()).foregroundStyle(Color.online)
            }
            .lineLimit(1)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 10)
    }

    @ViewBuilder private var time: some View {
        if let start = call.connectedAt, call.machine.phase == .active { Text(start, style: .timer) } else { Text(call.statusText).lineLimit(1) }
    }
}

// MARK: Поверх других приложений

/// Системное маленькое окно. Начинается само, когда из видеозвонка уходят в другое приложение.
@MainActor
final class CallPip: NSObject, AVPictureInPictureControllerDelegate {
    private let controller: AVPictureInPictureController
    private let source: AVPictureInPictureController.ContentSource
    private let content = AVPictureInPictureVideoCallViewController()

    init?(source view: UIView, content screen: UIViewController) {
        guard AVPictureInPictureController.isPictureInPictureSupported() else { return nil }
        content.preferredContentSize = CGSize(width: 720, height: 1280)
        content.addChild(screen)
        screen.view.frame = content.view.bounds
        screen.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        screen.view.backgroundColor = UIColor(Color.hex(0x17212B))
        content.view.addSubview(screen.view)
        screen.didMove(toParent: content)
        source = .init(activeVideoCallSourceView: view, contentViewController: content)
        controller = AVPictureInPictureController(contentSource: source)
        controller.canStartPictureInPictureAutomaticallyFromInline = true
        super.init()
        controller.contentSource = nil
        controller.delegate = self
        NotificationCenter.default.addObserver(self, selector: #selector(returned), name: UIApplication.didBecomeActiveNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(resized), name: FrameFeeder.didResize, object: nil)
    }

    /// Без видео окно не нужно: разговор и так продолжается, а сверху экрана видна системная отметка о звонке.
    var isAllowed = false {
        didSet {
            guard isAllowed != oldValue else { return }
            if !isAllowed { controller.stopPictureInPicture() }
            controller.contentSource = isAllowed ? source : nil
        }
    }

    func close() {
        isAllowed = false
        NotificationCenter.default.removeObserver(self)
    }

    /// Вернулись в «Рядом» через значок, а не через само окно: второе изображение лишнее.
    @objc private func returned() {
        if controller.isPictureInPictureActive { controller.stopPictureInPicture() }
    }

    @objc private func resized(_ note: Notification) {
        if let size = note.object as? CGSize, size != content.preferredContentSize { content.preferredContentSize = size }
    }

    nonisolated func pictureInPictureController(_: AVPictureInPictureController, restoreUserInterfaceForPictureInPictureStopWithCompletionHandler completion: @escaping (Bool) -> Void) {
        completion(true)
    }
}

/// То, что видно в системном окне: собеседник или его фото, пока камера выключена.
struct PipContent: View {
    let call: CallCenter.Call

    var body: some View {
        ZStack {
            Color.hex(0x17212B)
            VStack(spacing: 8) {
                Avatar(name: call.name, id: call.peer, size: 72)
                Text(call.name).font(.footnote.weight(.semibold)).foregroundStyle(.white).lineLimit(1).minimumScaleFactor(0.7).padding(.horizontal, 6)
            }
            if let track = call.peerTrack { SampleVideo(track: track) }
        }
        .ignoresSafeArea()
    }
}

/// Картинка через AVSampleBufferDisplayLayer: в системном окне на iOS 17 другая не показывается.
struct SampleVideo: UIViewRepresentable {
    let track: RTCVideoTrack

    func makeUIView(context _: Context) -> SampleView {
        let view = SampleView()
        view.track = track
        return view
    }

    func updateUIView(_ view: SampleView, context _: Context) { view.track = track }
    static func dismantleUIView(_ view: SampleView, coordinator _: ()) { view.track = nil }
}

final class SampleView: UIView {
    private let display = AVSampleBufferDisplayLayer()
    private let feeder: FrameFeeder
    private var turn = RTCVideoRotation._0

    var track: RTCVideoTrack? {
        didSet {
            guard track !== oldValue else { return }
            oldValue?.remove(feeder)
            track?.add(feeder)
        }
    }

    init() {
        display.videoGravity = .resizeAspectFill
        feeder = FrameFeeder(display.sampleBufferRenderer)
        super.init(frame: .zero)
        clipsToBounds = true
        layer.addSublayer(display)
        feeder.onTurn = { [weak self] turn in
            DispatchQueue.main.async {
                self?.turn = turn
                self?.setNeedsLayout()
            }
        }
    }

    @available(*, unavailable) required init?(coder _: NSCoder) { fatalError() }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        feeder.isShown = window != nil
    }

    /// Кадр приходит как его снял датчик, поворот указан отдельно.
    override func layoutSubviews() {
        super.layoutSubviews()
        let isSideways = turn == ._90 || turn == ._270
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        display.setAffineTransform(.identity)
        display.bounds = isSideways ? CGRect(x: 0, y: 0, width: bounds.height, height: bounds.width) : bounds
        display.position = CGPoint(x: bounds.midX, y: bounds.midY)
        display.setAffineTransform(CGAffineTransform(rotationAngle: CGFloat(turn.rawValue) * .pi / 180))
        CATransaction.commit()
    }
}

/// Переводит кадры WebRTC в вид, который понимает AVSampleBufferDisplayLayer. Кадры приходят по одному с потока декодера.
final class FrameFeeder: NSObject, RTCVideoRenderer {
    static let didResize = Notification.Name("ryadom.pip.size")

    private let output: AVSampleBufferVideoRenderer
    private let lock = NSLock()
    private var shown = false
    private var size = CGSize.zero
    private var turn: RTCVideoRotation?
    private var pool: CVPixelBufferPool?
    private var poolSize: (Int32, Int32) = (0, 0)
    var onTurn: ((RTCVideoRotation) -> Void)?

    init(_ output: AVSampleBufferVideoRenderer) { self.output = output }

    /// Пока окна нет, кадры не переводим: это лишняя работа для телефона.
    var isShown: Bool {
        get { lock.withLock { shown } }
        set { lock.withLock { shown = newValue } }
    }

    func setSize(_: CGSize) {}

    func renderFrame(_ frame: RTCVideoFrame?) {
        guard let frame, isShown, let pixels = pixels(of: frame), let sample = sample(pixels) else { return }
        let isSideways = frame.rotation == ._90 || frame.rotation == ._270
        let upright = isSideways ? CGSize(width: Int(frame.height), height: Int(frame.width)) : CGSize(width: Int(frame.width), height: Int(frame.height))
        if upright != size {
            size = upright
            DispatchQueue.main.async { NotificationCenter.default.post(name: Self.didResize, object: upright) }
        }
        if frame.rotation != turn {
            turn = frame.rotation
            onTurn?(frame.rotation)
        }
        if output.status == .failed { output.flush() }
        output.enqueue(sample)
    }

    private func pixels(of frame: RTCVideoFrame) -> CVPixelBuffer? {
        if let ready = frame.buffer as? RTCCVPixelBuffer, !ready.requiresCropping() { return ready.pixelBuffer }
        let planes = frame.buffer.toI420()
        guard let target = blank(planes.width, planes.height) else { return nil }
        CVPixelBufferLockBaseAddress(target, [])
        defer { CVPixelBufferUnlockBaseAddress(target, []) }
        guard let light = CVPixelBufferGetBaseAddressOfPlane(target, 0), let color = CVPixelBufferGetBaseAddressOfPlane(target, 1) else { return nil }
        let lightRow = CVPixelBufferGetBytesPerRowOfPlane(target, 0), colorRow = CVPixelBufferGetBytesPerRowOfPlane(target, 1)
        for row in 0 ..< Int(planes.height) { memcpy(light + row * lightRow, planes.dataY + row * Int(planes.strideY), Int(planes.width)) }
        // Цвет у WebRTC лежит в двух плоскостях, а iPhone ждёт его парами.
        for row in 0 ..< Int(planes.chromaHeight) {
            let to = (color + row * colorRow).assumingMemoryBound(to: UInt8.self)
            let u = planes.dataU + row * Int(planes.strideU), v = planes.dataV + row * Int(planes.strideV)
            for x in 0 ..< Int(planes.chromaWidth) {
                to[2 * x] = u[x]
                to[2 * x + 1] = v[x]
            }
        }
        return target
    }

    private func blank(_ width: Int32, _ height: Int32) -> CVPixelBuffer? {
        if pool == nil || poolSize != (width, height) {
            pool = nil
            let look: [CFString: Any] = [kCVPixelBufferWidthKey: width, kCVPixelBufferHeightKey: height, kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any],
                                         kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange]
            CVPixelBufferPoolCreate(nil, nil, look as CFDictionary, &pool)
            poolSize = (width, height)
        }
        guard let pool else { return nil }
        var buffer: CVPixelBuffer?
        CVPixelBufferPoolCreatePixelBuffer(nil, pool, &buffer)
        return buffer
    }

    private func sample(_ pixels: CVPixelBuffer) -> CMSampleBuffer? {
        var format: CMVideoFormatDescription?
        CMVideoFormatDescriptionCreateForImageBuffer(allocator: nil, imageBuffer: pixels, formatDescriptionOut: &format)
        guard let format else { return nil }
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()), decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        CMSampleBufferCreateReadyWithImageBuffer(allocator: nil, imageBuffer: pixels, formatDescription: format, sampleTiming: &timing, sampleBufferOut: &sample)
        if let sample, let notes = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true) as? [NSMutableDictionary] {
            notes.first?[kCMSampleAttachmentKey_DisplayImmediately] = true
        }
        return sample
    }
}
