import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

/// Приглашение из ссылки `https://chat.example.ru/i#t=…` или `ryadom://invite?s=…&t=…`.
public struct InviteLink: Equatable, Sendable {
    public let server: URL
    public let token: String

    public init?(_ text: String) {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let parts = URLComponents(string: text), let scheme = parts.scheme?.lowercased() else { return nil }
        var server: URL?
        var fields: [String: String] = [:]
        if scheme == "ryadom", parts.host == "invite" {
            for item in parts.queryItems ?? [] { fields[item.name] = item.value }
            if let host = fields["s"], !host.isEmpty, !host.contains("/"), !host.contains("@") { server = URL(string: "https://" + host) }
        } else if scheme == "https" || Self.isTestServer(parts), parts.path == "/i" {
            var fragment = URLComponents()
            fragment.percentEncodedQuery = parts.percentEncodedFragment
            for item in fragment.queryItems ?? [] { fields[item.name] = item.value }
            var base = URLComponents()
            base.scheme = scheme
            base.host = parts.host
            base.port = parts.port
            server = base.url
        }
        guard let server, server.host != nil, let token = fields["t"], token.count == 32,
              token.allSatisfy({ $0.isASCII && ($0.isLowercase || $0.isNumber) }) else { return nil }
        self.server = server
        self.token = token
    }

    /// Без TLS приложение работает только с тестовым стендом на зарезервированном домене `.test`.
    private static func isTestServer(_ parts: URLComponents) -> Bool {
        parts.scheme == "http" && parts.host?.hasSuffix(".test") == true
    }

    public var deepLink: URL? {
        var c = URLComponents()
        c.scheme = "ryadom"
        c.host = "invite"
        c.queryItems = [.init(name: "s", value: server.host), .init(name: "t", value: token)]
        return c.url
    }
}

/// Шесть цифр, которые человек и администратор сверяют голосом.
/// Каждый телефон считает их сам из ключа устройства.
public enum PairingCode {
    public static func make(claimID: String, publicKey: Data) -> String {
        var data = Data("ryadom-pairing\n\(claimID)\n".utf8)
        data.append(publicKey)
        let digest = SHA256.hash(data: data)
        let number = digest.prefix(4).reduce(UInt32(0)) { $0 << 8 | UInt32($1) } % 1_000_000
        let digits = String(format: "%06d", number)
        return digits.prefix(3) + " " + digits.suffix(3)
    }
}

/// Ключ телефона на время регистрации. В приложении он лежит в Keychain и не покидает устройство.
public struct DeviceKey: @unchecked Sendable {
    private let key: P256.Signing.PrivateKey
    public init() { key = P256.Signing.PrivateKey() }
    public init(rawRepresentation: Data) throws { key = try .init(rawRepresentation: rawRepresentation) }
    public var rawRepresentation: Data { key.rawRepresentation }
    public var publicKey: Data { key.publicKey.x963Representation }

    func sign(claimID: String, action: String, now: Date = ServerClock.now) throws -> SignedRequest {
        let timestamp = Int64(now.timeIntervalSince1970)
        let signature = try key.signature(for: Data("ryadom-claim\n\(claimID)\n\(action)\n\(timestamp)".utf8))
        return SignedRequest(timestamp: timestamp, signature: signature.derRepresentation.base64EncodedString())
    }
}

struct SignedRequest: Encodable {
    let timestamp: Int64
    let signature: String
}
