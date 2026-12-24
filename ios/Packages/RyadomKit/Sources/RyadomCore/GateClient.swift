import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

public struct GateError: Error, Decodable, LocalizedError, Equatable, Sendable {
    public let code: String
    public let message: String
    public var errorDescription: String? { message }
    public init(code: String, message: String) {
        self.code = code
        self.message = message
    }
}

public struct ClaimResult: Codable, Sendable {
    public let claimId, displayName, familyName, status: String
}

public struct Credentials: Codable, Sendable {
    public let homeserver, userId, password, displayName, role: String
    public let newDevice: Bool
}

public struct Member: Codable, Identifiable, Hashable, Sendable {
    public let userId, displayName, role: String
    public let birthday: Birthday?
    /// Пометка из приглашения. Приходит только тому, кто пригласил.
    public let note: String?
    /// Короткое имя без «@». Пустое, пока человек его не выбрал.
    public let username: String?
    /// Кто пригласил. Приходит только в общем списке администратора.
    public let invitedBy: String?
    public var handle: String? { username.flatMap { $0.isEmpty ? nil : "@" + $0 } }
    public var id: String { userId }
    public var isAdmin: Bool { role == "admin" }

    /// Подходит ли человек под поиск: часть имени или короткого имени. С «@» впереди ищем только по короткому.
    public func matches(_ query: String) -> Bool {
        let text = query.trimmingCharacters(in: .whitespaces)
        if text.isEmpty { return true }
        let short = username ?? ""
        if text.hasPrefix("@") { return !short.isEmpty && (text.count == 1 || short.localizedCaseInsensitiveContains(text.dropFirst())) }
        return displayName.localizedCaseInsensitiveContains(text) || short.localizedCaseInsensitiveContains(text)
    }

    /// Кого пригласил этот человек, кого пригласили они, и так далее.
    public static func invited(by user: String, among people: [Member]) -> [Member] {
        var found: [Member] = [], hosts: Set<String> = [user]
        while true {
            let next = people.filter { person in person.userId != user && person.invitedBy.map(hosts.contains) == true && !found.contains(person) }
            if next.isEmpty { return found }
            found += next
            hosts = Set(next.map(\.userId))
        }
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        userId = try c.decode(String.self, forKey: .userId)
        displayName = try c.decode(String.self, forKey: .displayName)
        role = try c.decodeIfPresent(String.self, forKey: .role) ?? "member" // о людях не из контактов роль не приходит
        birthday = (try c.decodeIfPresent(String.self, forKey: .birthday)).flatMap { Birthday($0) } // пустая строка: даты нет
        note = try c.decodeIfPresent(String.self, forKey: .note)
        username = try c.decodeIfPresent(String.self, forKey: .username)
        invitedBy = try c.decodeIfPresent(String.self, forKey: .invitedBy)
    }
}

public struct Me: Codable, Sendable {
    public let userId, displayName, role, deviceId, familyName: String
    /// Сервер умеет менять имя. У прежних версий сервера этого поля нет.
    public let canRename: Bool?
    /// Приглашать могут все, у каждого свои контакты и короткое имя. У прежних версий сервера этих полей нет.
    public let canInvite: Bool?
    /// Сервер хранит общий каталог стикеров.
    public let canStickers: Bool?
    /// Администратор вписал ключ базы гифок.
    public let canGifs: Bool?
    public let username: String?
    public var isAdmin: Bool { role == "admin" }
}

public struct NewInvite: Codable, Identifiable, Sendable {
    public let id, link, code: String
    public let expiresAt: Int64
}

public struct OpenInvite: Codable, Identifiable, Sendable {
    public let id, displayName: String
    public let expiresAt: Int64
    public let attempts: Int
}

public struct PendingClaim: Codable, Identifiable, Sendable {
    public let id, displayName, publicKey, deviceModel, ip: String
    public let createdAt: Int64
    public let newDevice: Bool
    /// Как человек назвал себя сам и что администратор написал в приглашении. Прежний сервер этого не присылает.
    public let chosenName, note: String?
    public var name: String { chosenName.flatMap { $0.isEmpty ? nil : $0 } ?? displayName }
    public var pairingCode: String {
        PairingCode.make(claimID: id, publicKey: Data(base64Encoded: publicKey) ?? Data())
    }
}

public struct FamilyDevice: Codable, Identifiable, Sendable {
    public let deviceId: String
    public let displayName: String?
    public let lastSeen: Int64?
    public var id: String { deviceId }
    enum CodingKeys: String, CodingKey {
        case deviceId = "device_id", displayName = "display_name", lastSeen = "last_seen_ts"
    }
}

public struct ICEServer: Codable, Sendable {
    public let urls: [String]
    public let username, credential: String?
}

public struct CallRecord: Codable, Equatable, Sendable {
    public enum State: String, Codable, Sendable { case ringing, answered, ended, missed, declined }
    public let id, from, to: String
    public let video: Bool
    public let state: State
    public let answeredBy: String?
}

public enum PushKind: String, Sendable { case voip, alert }

/// Клиент сервера `gate`: приглашения, push, состояние звонков, устройства.
public struct GateClient: Sendable {
    public typealias TokenProvider = @Sendable () throws -> String
    private let base: URL
    private let token: TokenProvider?
    private let session: URLSession

    public init(server: URL, token: TokenProvider? = nil) {
        base = server
        self.token = token
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 35
        config.httpShouldSetCookies = false
        session = URLSession(configuration: config)
    }

    // MARK: Регистрация

    public func claim(_ invite: InviteLink, code: String, key: DeviceKey, deviceModel: String, name: String?, birthday: Birthday?, asksName: Bool = true) async throws -> ClaimResult {
        struct Body: Encodable { let token, code, publicKey, deviceModel, birthday, displayName: String; let asksName: Bool }
        // Сервер отвечает `name_required` и `birthday_required`, пока чего-то не хватает. Прежний сервер об имени не спросит.
        return try await send("POST", "invites/claim", body: Body(
            token: invite.token, code: code, publicKey: key.publicKey.base64EncodedString(), deviceModel: deviceModel,
            birthday: birthday?.text ?? "", displayName: name ?? "", asksName: asksName))
    }

    public func claimStatus(_ id: String, key: DeviceKey) async throws -> String {
        struct Reply: Decodable { let status: String }
        let reply: Reply = try await signed(id, "status", key)
        return reply.status
    }

    public func redeem(_ id: String, key: DeviceKey) async throws -> Credentials {
        try await signed(id, "redeem", key)
    }

    /// Отказ мог прийти из-за сбитых часов телефона. Время сервера стало известно из этого же ответа, поэтому пробуем ещё раз.
    private func signed<R: Decodable>(_ id: String, _ action: String, _ key: DeviceKey) async throws -> R {
        let before = ServerClock.offset
        do { return try await send("POST", "claims/\(id)/\(action)", body: key.sign(claimID: id, action: action)) } catch let error as GateError {
            guard abs(ServerClock.offset - before) > 5 else { throw error }
            return try await send("POST", "claims/\(id)/\(action)", body: key.sign(claimID: id, action: action))
        }
    }

    public func completeClaim(_ id: String) async throws { try await run("POST", "claims/\(id)/complete") }

    // MARK: Семья

    public func me() async throws -> Me { try await send("GET", "me") }
    public func rename(_ name: String) async throws -> Me { try await send("PUT", "me/name", body: ["displayName": name]) }
    /// Свои контакты и сам человек. Прежний сервер присылает всех.
    public func members() async throws -> [Member] { try await send("GET", "members") }
    public func setUsername(_ username: String) async throws -> Me { try await send("PUT", "me/username", body: ["username": username]) }
    /// Поиск только по точному короткому имени.
    public func find(username: String) async throws -> Member? {
        do { return try await send("GET", "people?username=\(escape(username))") } catch let error as GateError where error.code == "not_found" { return nil }
    }
    /// Имена людей из общих чатов, которых нет в контактах.
    public func people(_ ids: [String]) async throws -> [Member] { try await send("POST", "people", body: ["ids": ids]) }
    public func addContact(_ userID: String) async throws { try await run("PUT", "contacts/\(escape(userID))") }
    public func removeContact(_ userID: String) async throws { try await run("DELETE", "contacts/\(escape(userID))") }
    /// Пометку видит только пригласивший, имя человек выбирает сам.
    public func invite(note: String) async throws -> NewInvite { try await send("POST", "invites", body: ["note": note]) }
    public func devices() async throws -> [FamilyDevice] { try await send("GET", "devices") }
    public func revokeDevice(_ id: String) async throws { try await run("DELETE", "devices/\(escape(id))") }

    // MARK: Уведомления

    public func registerPush(_ kind: PushKind, token: String, sandbox: Bool) async throws {
        struct Body: Encodable { let token: String; let sandbox: Bool }
        let _: Ignored = try await send("PUT", "push/\(kind.rawValue)", body: Body(token: token, sandbox: sandbox))
    }

    public func sendTestPush() async throws { try await run("POST", "push/test") }

    public func isHealthy() async throws -> Bool {
        struct Reply: Decodable { let ok, push: Bool }
        let reply: Reply = try await send("GET", "health")
        return reply.ok && reply.push
    }

    // MARK: Вложения

    private struct PresenceBody: Encodable { let active: Bool; let ask: [String] }
    private struct PresenceAnswer: Decodable { let people: [Seen] }
    /// Говорит, открыто ли приложение на экране, и спрашивает о других. Кто не взаимный контакт, того в ответе нет.
    public func presence(isActive: Bool, ask: [String]) async throws -> [Seen] {
        let answer: PresenceAnswer = try await send("POST", "presence", body: PresenceBody(active: isActive, ask: ask))
        return answer.people
    }

    private struct MediaBody: Encodable { var to: String?; let ids: [String] }
    /// Своё вложение ушло в личный чат. Сервер сотрёт его, когда сохранят все телефоны обоих.
    public func mediaSent(_ ids: [String], to user: String) async throws { let _: Ignored = try await send("POST", "media/sent", body: MediaBody(to: user, ids: ids)) }
    public func mediaSaved(_ ids: [String]) async throws { let _: Ignored = try await send("POST", "media/saved", body: MediaBody(ids: ids)) }
    /// Только загруженное самим.
    public func mediaDelete(_ ids: [String]) async throws { let _: Ignored = try await send("POST", "media/delete", body: MediaBody(ids: ids)) }

    // MARK: Звонки

    public func iceServers() async throws -> [ICEServer] {
        struct Reply: Decodable { let iceServers: [ICEServer] }
        let reply: Reply = try await send("GET", "turn")
        return reply.iceServers
    }

    public func startCall(id: String, to: String, video: Bool) async throws -> CallRecord {
        struct Body: Encodable { let id, to: String; let video: Bool }
        struct Reply: Decodable { let call: CallRecord }
        let reply: Reply = try await send("POST", "calls", body: Body(id: id, to: to, video: video))
        return reply.call
    }

    /// Отвечает сразу, если состояние уже не `known`, иначе ждёт изменения до 25 секунд.
    public func waitCall(id: String, known: CallRecord.State) async throws -> CallRecord {
        try await send("GET", "calls/\(escape(id))?known=\(known.rawValue)")
    }

    @discardableResult
    public func answerCall(id: String) async throws -> CallRecord { try await send("POST", "calls/\(escape(id))/answer") }
    @discardableResult
    public func declineCall(id: String) async throws -> CallRecord { try await send("POST", "calls/\(escape(id))/decline") }
    @discardableResult
    public func endCall(id: String) async throws -> CallRecord { try await send("POST", "calls/\(escape(id))/end") }

    // MARK: Администратор

    /// Все участники, а не только свои контакты.
    public func everyone() async throws -> [Member] { try await send("GET", "admin/members") }

    /// Для прежнего сервера и для нового администратора.
    public func createInvite(note: String, admin: Bool = false) async throws -> NewInvite {
        let note = note.trimmingCharacters(in: .whitespaces)
        return try await send("POST", "admin/invites", body: ["displayName": note.isEmpty ? "Новый участник" : note, "role": admin ? "admin" : "member"])
    }

    /// Приглашение для нового телефона человека, который уже есть в семье.
    public func createDeviceInvite(userID: String) async throws -> NewInvite {
        try await send("POST", "admin/invites", body: ["userId": userID])
    }

    public func openInvites() async throws -> [OpenInvite] { try await send("GET", "admin/invites") }
    public func revokeInvite(_ id: String) async throws { try await run("DELETE", "admin/invites/\(id)") }
    public func pendingClaims() async throws -> [PendingClaim] { try await send("GET", "admin/claims") }
    public func decide(_ claimID: String, approve: Bool) async throws {
        try await run("POST", "admin/claims/\(claimID)/\(approve ? "approve" : "reject")")
    }
    public func devices(of userID: String) async throws -> [FamilyDevice] { try await send("GET", "admin/members/\(escape(userID))/devices") }
    public func revokeDevice(_ id: String, of userID: String) async throws {
        try await run("DELETE", "admin/members/\(escape(userID))/devices/\(escape(id))")
    }
    public func removeMember(_ userID: String) async throws { try await run("DELETE", "admin/members/\(escape(userID))") }

    // MARK: Внутреннее

    private struct Ignored: Decodable { init(from decoder: Decoder) throws {} }
    private struct Empty: Encodable {}

    func escape(_ s: String) -> String {
        s.addingPercentEncoding(withAllowedCharacters: .alphanumerics.union(.init(charactersIn: "-._~"))) ?? s
    }

    func run(_ method: String, _ path: String) async throws {
        let _: Ignored = try await send(method, path)
    }

    func send<R: Decodable>(_ method: String, _ path: String) async throws -> R {
        try await send(method, path, body: Optional<Empty>.none)
    }

    func send<B: Encodable, R: Decodable>(_ method: String, _ path: String, body: B?) async throws -> R {
        let data = try await load(method, path, type: "application/json", data: try body.map { try JSONEncoder().encode($0) })
        return try JSONDecoder().decode(R.self, from: data)
    }

    func load(_ method: String, _ path: String, type: String = "", data body: Data? = nil) async throws -> Data {
        guard let url = URL(string: base.absoluteString + "/gate/v1/" + path) else { throw URLError(.badURL) }
        var request = URLRequest(url: url)
        request.httpMethod = method
        if let token { request.setValue("Bearer " + (try token()), forHTTPHeaderField: "Authorization") }
        if let body {
            request.setValue(type, forHTTPHeaderField: "Content-Type")
            request.httpBody = body
        }
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse else { throw URLError(.badServerResponse) }
        ServerClock.learn(http.value(forHTTPHeaderField: "Date"))
        guard http.statusCode == 200 else {
            throw (try? JSONDecoder().decode(GateError.self, from: data))
                ?? GateError(code: "http_\(http.statusCode)", message: "Сервер ответил ошибкой \(http.statusCode)")
        }
        return data
    }
}
