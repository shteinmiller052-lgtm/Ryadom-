import AVFoundation
import RyadomCore
import WebRTC

/// Звук и видео одного разговора. WebRTC сам шифрует его DTLS-SRTP, а отпечаток ключа
/// приходит внутри сквозного шифрования, поэтому TURN видит только шифротекст.
final class CallMedia: NSObject {
    enum State { case connected, disconnected, failed }

    static let factory: RTCPeerConnectionFactory = {
        RTCInitializeSSL()
        return RTCPeerConnectionFactory(encoderFactory: RTCDefaultVideoEncoderFactory(), decoderFactory: RTCDefaultVideoDecoderFactory())
    }()

    private let connection: RTCPeerConnection
    private let microphone: RTCAudioTrack
    /// Своя картинка. Дорожка есть в каждом звонке, поэтому камеру можно включить без нового согласования.
    let ownVideo: RTCVideoTrack
    private let capturer: RTCCameraVideoCapturer
    var session: AVCaptureSession { capturer.captureSession }
    private(set) var isFront = true
    private var isCapturing = false
    var onCandidate: ((CallSignal.Candidate) -> Void)?
    var onState: ((State) -> Void)?

    init?(servers: [ICEServer]) {
        let config = RTCConfiguration()
        config.iceServers = servers.map { RTCIceServer(urlStrings: $0.urls, username: $0.username, credential: $0.credential) }
        config.sdpSemantics = .unifiedPlan
        config.bundlePolicy = .maxBundle
        config.rtcpMuxPolicy = .require
        config.continualGatheringPolicy = .gatherContinually // переход Wi-Fi ↔ LTE без обрыва
        config.keyType = .ECDSA
        let none = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        guard let connection = Self.factory.peerConnection(with: config, constraints: none, delegate: nil) else { return nil }
        self.connection = connection
        microphone = Self.factory.audioTrack(with: Self.factory.audioSource(with: none), trackId: "audio")
        let source = Self.factory.videoSource()
        capturer = RTCCameraVideoCapturer(delegate: source)
        ownVideo = Self.factory.videoTrack(with: source, trackId: "video")
        ownVideo.isEnabled = false
        super.init()
        // С iOS 18 приложениям со звонками камера доступна и в окне поверх других приложений.
        if session.isMultitaskingCameraAccessSupported {
            session.beginConfiguration()
            session.isMultitaskingCameraAccessEnabled = true
            session.commitConfiguration()
        }
        connection.delegate = self
        connection.add(microphone, streamIds: ["call"])
        if let sender = connection.add(ownVideo, streamIds: ["call"]) {
            let parameters = sender.parameters
            parameters.encodings.forEach { $0.maxBitrateBps = 1_800_000 }
            sender.parameters = parameters
        }
    }

    private var videoLine: RTCRtpTransceiver? { connection.transceivers.first { $0.mediaType == .video } }

    /// Обе стороны умеют видео. Известно после обмена предложением и ответом.
    var canVideo: Bool {
        guard let line = videoLine else { return false }
        var direction = RTCRtpTransceiverDirection.inactive
        return line.currentDirection(&direction) && direction == .sendRecv
    }

    var peerVideo: RTCVideoTrack? { videoLine?.receiver.track as? RTCVideoTrack }

    /// Камера работает только пока включена: зелёная точка на iPhone гаснет сразу после выключения.
    func setCamera(on: Bool) async throws {
        ownVideo.isEnabled = on
        guard on != isCapturing else { return }
        isCapturing = on
        guard on else { return await capturer.stopCapture() }
        do { try await capture() } catch {
            isCapturing = false
            ownVideo.isEnabled = false
            throw error
        }
    }

    func flipCamera() async throws {
        isFront.toggle()
        if isCapturing { try await capture() }
    }

    private func capture() async throws {
        let position = isFront ? AVCaptureDevice.Position.front : .back
        guard let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: position),
              let format = RTCCameraVideoCapturer.supportedFormats(for: device).min(by: { Self.distance($0) < Self.distance($1) })
        else { throw CocoaError(.featureUnsupported) }
        let top = format.videoSupportedFrameRateRanges.map(\.maxFrameRate).max() ?? 30
        try await capturer.startCapture(with: device, format: format, fps: Int(min(30, top)))
    }

    /// Насколько формат далёк от 1280×720.
    private static func distance(_ format: AVCaptureDevice.Format) -> Int32 {
        let size = CMVideoFormatDescriptionGetDimensions(format.formatDescription)
        return abs(size.width - 1280) + abs(size.height - 720)
    }

    var isMuted: Bool {
        get { !microphone.isEnabled }
        set { microphone.isEnabled = !newValue }
    }

    func makeOffer(restart: Bool) async throws -> String {
        let constraints = RTCMediaConstraints(
            mandatoryConstraints: restart ? [kRTCMediaConstraintsIceRestart: kRTCMediaConstraintsValueTrue] : nil, optionalConstraints: nil)
        let sdp = try await makeSDP { self.connection.offer(for: constraints, completionHandler: $0) }
        try await apply { self.connection.setLocalDescription(sdp, completionHandler: $0) }
        return sdp.sdp
    }

    func accept(offer: String) async throws -> String {
        try await apply { self.connection.setRemoteDescription(RTCSessionDescription(type: .offer, sdp: offer), completionHandler: $0) }
        let none = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        let sdp = try await makeSDP { self.connection.answer(for: none, completionHandler: $0) }
        try await apply { self.connection.setLocalDescription(sdp, completionHandler: $0) }
        return sdp.sdp
    }

    func accept(answer: String) async throws {
        try await apply { self.connection.setRemoteDescription(RTCSessionDescription(type: .answer, sdp: answer), completionHandler: $0) }
    }

    func add(_ candidates: [CallSignal.Candidate]) {
        for c in candidates {
            connection.add(RTCIceCandidate(sdp: c.sdp, sdpMLineIndex: c.line, sdpMid: c.mid)) { _ in }
        }
    }

    func close() {
        onState = nil
        onCandidate = nil
        if isCapturing { capturer.stopCapture() }
        connection.close()
    }

    private func makeSDP(_ body: @escaping (@escaping @Sendable (RTCSessionDescription?, Error?) -> Void) -> Void) async throws -> RTCSessionDescription {
        try await withCheckedThrowingContinuation { continuation in
            body { sdp, error in
                if let sdp { continuation.resume(returning: sdp) } else { continuation.resume(throwing: error ?? CocoaError(.featureUnsupported)) }
            }
        }
    }

    private func apply(_ body: @escaping (@escaping @Sendable (Error?) -> Void) -> Void) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            body { error in
                if let error { continuation.resume(throwing: error) } else { continuation.resume() }
            }
        }
    }
}

extension CallMedia: RTCPeerConnectionDelegate {
    func peerConnection(_: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {
        onCandidate?(.init(sdp: candidate.sdp, line: candidate.sdpMLineIndex, mid: candidate.sdpMid))
    }
    func peerConnection(_: RTCPeerConnection, didChange newState: RTCPeerConnectionState) {
        switch newState {
        case .connected: onState?(.connected)
        case .disconnected: onState?(.disconnected)
        case .failed: onState?(.failed)
        default: break
        }
    }
    func peerConnection(_: RTCPeerConnection, didChange _: RTCSignalingState) {}
    func peerConnection(_: RTCPeerConnection, didAdd _: RTCMediaStream) {}
    func peerConnection(_: RTCPeerConnection, didRemove _: RTCMediaStream) {}
    func peerConnectionShouldNegotiate(_: RTCPeerConnection) {}
    func peerConnection(_: RTCPeerConnection, didChange _: RTCIceConnectionState) {}
    func peerConnection(_: RTCPeerConnection, didChange _: RTCIceGatheringState) {}
    func peerConnection(_: RTCPeerConnection, didRemove _: [RTCIceCandidate]) {}
    func peerConnection(_: RTCPeerConnection, didOpen _: RTCDataChannel) {}
}

/// Гудки для звонящего: 425 Гц, секунда звука и три секунды тишины.
final class Ringback {
    private var player: AVAudioPlayer?

    func start() {
        let rate = 8000, seconds = 4
        var samples = Data(capacity: rate * seconds * 2)
        for i in 0 ..< rate * seconds {
            let t = Double(i) / Double(rate)
            let edge = min(1, min(t, max(0, 1 - t)) / 0.02) // без щелчков в начале и в конце
            let value = t < 1 ? Int16(sin(2 * .pi * 425 * t) * 5000 * edge) : 0
            withUnsafeBytes(of: value.littleEndian) { samples.append(contentsOf: $0) }
        }
        var wav = Data()
        func put(_ s: String) { wav.append(contentsOf: s.utf8) }
        func put32(_ v: Int) { withUnsafeBytes(of: UInt32(v).littleEndian) { wav.append(contentsOf: $0) } }
        func put16(_ v: Int) { withUnsafeBytes(of: UInt16(v).littleEndian) { wav.append(contentsOf: $0) } }
        put("RIFF"); put32(36 + samples.count); put("WAVEfmt "); put32(16); put16(1); put16(1)
        put32(rate); put32(rate * 2); put16(2); put16(16); put("data"); put32(samples.count)
        wav.append(samples)
        player = try? AVAudioPlayer(data: wav)
        player?.numberOfLoops = -1
        player?.play()
    }

    func stop() {
        player?.stop()
        player = nil
    }
}
