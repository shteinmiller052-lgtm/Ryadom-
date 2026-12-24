import Foundation

/// Сигнал звонка. Идёт внутри Olm-шифрования от телефона к телефону;
/// отпечаток DTLS из SDP тем самым подтверждён ключами собеседника.
public struct CallSignal: Codable, Equatable, Sendable {
    public static let eventType = "app.ryadom.call"

    public struct Candidate: Codable, Equatable, Sendable {
        public let sdp: String
        public let line: Int32
        public let mid: String?
        public init(sdp: String, line: Int32, mid: String?) {
            self.sdp = sdp
            self.line = line
            self.mid = mid
        }
    }

    public enum Body: Equatable, Sendable {
        case offer(sdp: String, video: Bool, restart: Bool)
        case answer(sdp: String)
        case candidates([Candidate])
        /// Камера отправителя включена или выключена. Старые версии этот сигнал пропускают.
        case camera(on: Bool)
        case hangup
    }

    public let callID: String
    /// Устройство отправителя, чтобы собеседник отвечал именно ему.
    public let device: String
    public let sentAt: Date
    public let body: Body

    public init(callID: String, device: String, sentAt: Date = ServerClock.now, body: Body) {
        self.callID = callID
        self.device = device
        self.sentAt = sentAt
        self.body = body
    }

    private enum Keys: String, CodingKey { case v, call, device, ts, type, sdp, video, restart, candidates, on }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: Keys.self)
        guard try c.decode(Int.self, forKey: .v) == 1 else {
            throw DecodingError.dataCorruptedError(forKey: .v, in: c, debugDescription: "неизвестная версия")
        }
        callID = try c.decode(String.self, forKey: .call)
        device = try c.decode(String.self, forKey: .device)
        sentAt = Date(timeIntervalSince1970: Double(try c.decode(Int64.self, forKey: .ts)) / 1000)
        switch try c.decode(String.self, forKey: .type) {
        case "offer":
            body = .offer(sdp: try c.decode(String.self, forKey: .sdp), video: try c.decode(Bool.self, forKey: .video),
                          restart: try c.decodeIfPresent(Bool.self, forKey: .restart) ?? false)
        case "answer": body = .answer(sdp: try c.decode(String.self, forKey: .sdp))
        case "candidates": body = .candidates(try c.decode([Candidate].self, forKey: .candidates))
        case "camera": body = .camera(on: try c.decode(Bool.self, forKey: .on))
        case "hangup": body = .hangup
        default: throw DecodingError.dataCorruptedError(forKey: .type, in: c, debugDescription: "неизвестный сигнал")
        }
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: Keys.self)
        try c.encode(1, forKey: .v)
        try c.encode(callID, forKey: .call)
        try c.encode(device, forKey: .device)
        try c.encode(Int64(sentAt.timeIntervalSince1970 * 1000), forKey: .ts)
        switch body {
        case let .offer(sdp, video, restart):
            try c.encode("offer", forKey: .type)
            try c.encode(sdp, forKey: .sdp)
            try c.encode(video, forKey: .video)
            try c.encode(restart, forKey: .restart)
        case let .answer(sdp):
            try c.encode("answer", forKey: .type)
            try c.encode(sdp, forKey: .sdp)
        case let .candidates(list):
            try c.encode("candidates", forKey: .type)
            try c.encode(list, forKey: .candidates)
        case let .camera(on):
            try c.encode("camera", forKey: .type)
            try c.encode(on, forKey: .on)
        case .hangup: try c.encode("hangup", forKey: .type)
        }
    }
}

/// Кто на самом деле прислал сигнал, по данным криптографии, а не сервера.
public struct SignalSender: Equatable, Sendable {
    public let userID: String
    public let deviceID: String
    /// Устройство подписано ключом своего владельца.
    public let isTrusted: Bool
    public init(userID: String, deviceID: String, isTrusted: Bool) {
        self.userID = userID
        self.deviceID = deviceID
        self.isTrusted = isTrusted
    }
}
