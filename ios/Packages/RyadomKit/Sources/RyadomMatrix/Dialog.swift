import Foundation
import RyadomCore

/// Переписка с одним человеком. Обычно это одна комната, но если двое когда-то начали чат одновременно,
/// комнат две: лента показывает сообщения обеих по времени, и ни одно не теряется.
/// Действие с сообщением идёт в его комнату, а новое сообщение туда, где писали последним. Версия Android делает так же.
public final class Dialog: @unchecked Sendable {
    private let parts: [ChatTimeline]
    private let queue = DispatchQueue(label: "ryadom.dialog")
    private var lists: [String: [ChatMessage]] = [:]
    private var pinned: [String: [ChatMessage]] = [:]
    /// Комнаты, история которых загружена до начала или сейчас не загружается.
    private var complete: Set<String> = []
    private var observer: (@Sendable ([ChatMessage]) -> Void)?

    init(_ parts: [ChatTimeline]) { self.parts = parts }

    public func observe(_ f: @escaping @Sendable ([ChatMessage]) -> Void) async {
        queue.sync { observer = f }
        for part in parts {
            let id = part.roomID
            await part.observe { [weak self] list in
                guard let self else { return }
                queue.async {
                    self.lists[id] = list
                    self.publish()
                }
            }
        }
    }

    private func publish() { observer?(Self.merge(lists, complete: complete)) }

    public func observePinned(_ f: @escaping @Sendable ([ChatMessage]) -> Void) async throws {
        await parts[0].watch(parts.map(\.roomID))
        for part in parts {
            let id = part.roomID
            try await part.observePinned { [weak self] list in
                guard let self else { return }
                queue.async {
                    self.pinned[id] = list
                    f(self.pinned.values.flatMap { $0 }.sorted { $0.date < $1.date })
                }
            }
        }
    }

    public func canPin() async -> Bool {
        for part in parts where await !part.canPin() { return false }
        return true
    }

    public func pin(_ eventID: String, _ isOn: Bool) async throws {
        let id = queue.sync { pinned.first { $0.value.contains { $0.eventID == eventID } }?.key }
        try await (parts.first { $0.roomID == id } ?? part(event: eventID)).pin(eventID, isOn)
    }

    /// Пока одна из комнат загружена не до начала, более старое из других не показывается:
    /// иначе сообщения потом вставали бы в середину уже прочитанного.
    static func merge(_ lists: [String: [ChatMessage]], complete: Set<String>) -> [ChatMessage] {
        guard lists.count > 1 else { return lists.values.first ?? [] }
        let edge = lists.filter { !complete.contains($0.key) }.compactMap { $0.value.first?.date }.max() ?? .distantPast
        // Порядок внутри комнаты задаёт сервер, часы телефонов его не меняют.
        var rest = lists.sorted { $0.key < $1.key }.map { ArraySlice($0.value.drop { $0.date < edge }) }
        var result: [ChatMessage] = []
        while let next = rest.indices.filter({ !rest[$0].isEmpty }).min(by: { rest[$0].first!.date < rest[$1].first!.date }) { result.append(rest[next].removeFirst()) }
        return result
    }

    private var shownCount: Int { queue.sync { Self.merge(lists, complete: complete).count } }

    /// `true`, если загружено начало переписки.
    @discardableResult
    public func loadOlder(count: Int = 40) async throws -> Bool {
        guard parts.count > 1 else { return try await parts[0].loadOlder(count: count) }
        let before = shownCount
        for _ in 0 ..< 5 {
            let waiting = queue.sync { parts.filter { !complete.contains($0.roomID) } }
            if waiting.isEmpty { return true }
            await withTaskGroup(of: Void.self) { group in
                for part in waiting {
                    group.addTask {
                        // Без связи показываем всё, что уже есть на телефоне.
                        guard (try? await part.loadOlder(count: count)) ?? true else { return }
                        self.queue.sync { _ = self.complete.insert(part.roomID) }
                    }
                }
            }
            queue.sync { publish() }
            if shownCount >= before + 20 { break } // короткую переписку загружаем сразу целиком
        }
        return queue.sync { complete.count == parts.count }
    }

    private func part(where match: (ChatMessage) -> Bool) throws -> ChatTimeline {
        if parts.count == 1 { return parts[0] }
        let id = queue.sync { lists.first { $0.value.contains(where: match) }?.key }
        guard let part = parts.first(where: { $0.roomID == id }) else { throw MatrixError.notReady }
        return part
    }

    private func part(event id: String) throws -> ChatTimeline { try part { $0.eventID == id } }

    /// Куда писать новое: где сообщение новее, при равенстве меньший номер комнаты.
    private var main: ChatTimeline {
        let id = queue.sync { MatrixSession.preferred(parts.map { ($0.roomID, lists[$0.roomID]?.last?.date) }) }
        return parts.first { $0.roomID == id } ?? parts[0]
    }

    // MARK: Действия

    public func send(_ text: String, replyTo eventID: String? = nil) async throws {
        try await (eventID.map(part(event:)) ?? main).send(text, replyTo: eventID)
    }

    public func send(_ card: ContactCard, replyTo eventID: String? = nil) async throws {
        try await (eventID.map(part(event:)) ?? main).send(card, replyTo: eventID)
    }

    public func send(_ item: Outgoing, caption: String? = nil, replyTo eventID: String? = nil) async throws {
        try await (eventID.map(part(event:)) ?? main).send(item, caption: caption, replyTo: eventID)
    }

    public func resend(_ messageID: String) async throws { try await part { $0.id == messageID }.resend(messageID) }
    public func discard(_ messageID: String) async throws { try await part { $0.id == messageID }.discard(messageID) }
    public func edit(_ eventID: String, text: String) async throws { try await part(event: eventID).edit(eventID, text: text) }
    public func delete(_ eventID: String) async throws { try await part(event: eventID).delete(eventID) }
    public func react(_ eventID: String, emoji: String) async throws { try await part(event: eventID).react(eventID, emoji: emoji) }
    public func change() async throws -> RoomChange? {
        for part in parts { if let change = try await part.change() { return change } }
        return nil
    }
    public func acceptNewcomers(_ people: [String]) { for part in parts { part.acceptNewcomers(people) } }
    /// Комнат с одним человеком бывает две, а лишний обычно только в одной.
    public func expel(_ people: [String]) async throws {
        for part in parts {
            guard case let .strangers(here)? = try await part.change() else { continue }
            for user in here where people.contains(user) { try await part.expel(user) }
        }
    }

    public func markRead() async { for part in parts { await part.markRead() } }

    public func changedIdentities() async -> [String] {
        var changed: [String] = []
        for part in parts { for user in await part.changedIdentities() where !changed.contains(user) { changed.append(user) } }
        return changed
    }
}
