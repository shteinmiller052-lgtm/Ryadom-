import Foundation
import RyadomCore

extension ChatMessage {
    /// Что в сообщении писал человек: текст, подпись или имя файла. Служебные слова вроде «Фотография» не ищем.
    public var searchable: String? {
        guard isContent, eventID != nil, gif == nil else { return nil }
        guard let attachment else { return text }
        return attachment.caption ?? (attachment.kind == .file || attachment.kind == .audio ? attachment.name : nil)
    }
}

/// Поиск по переписке на самом телефоне: сервер её прочитать не может, и запрос к нему не уходит.
/// История читается назад от последних сообщений. Прочитанное остаётся в памяти, пока открыт поиск.
public actor HistorySearch {
    public struct Hit: Identifiable, Sendable, Equatable {
        public let rooms: [String]
        public let message: ChatMessage
        public var id: String { message.id }
        public init(rooms: [String], message: ChatMessage) { (self.rooms, self.message) = (rooms, message) }
    }
    public struct Step: Sendable {
        /// Новые сверху.
        public let hits: [Hit]
        /// До какого дня просмотрено, если это ещё не всё.
        public let reached: Date?
        public let isWhole: Bool
    }

    private final class Shelf: @unchecked Sendable {
        let rooms: [String]
        private let lock = NSLock()
        private var list: [ChatMessage] = []
        var dialog: Dialog?
        var isWhole = false
        init(rooms: [String]) { self.rooms = rooms }
        var messages: [ChatMessage] {
            get { lock.lock(); defer { lock.unlock() }; return list }
            set { lock.lock(); list = newValue; lock.unlock() }
        }
    }

    private let session: MatrixSession
    private let shelves: [Shelf]
    /// Столько найденного хватает, чтобы остановиться и ждать, пока человек попросит ещё.
    private static let enough = 200

    /// - Parameter chats: комнаты каждого чата, первыми те, где писали последними.
    public init(_ session: MatrixSession, chats: [[String]]) {
        self.session = session
        shelves = chats.map(Shelf.init)
    }

    private func step(_ query: TextQuery) -> Step {
        let hits = shelves.flatMap { shelf in shelf.messages.filter { $0.searchable.map(query.matches) == true }.map { Hit(rooms: shelf.rooms, message: $0) } }
        let isWhole = shelves.allSatisfy(\.isWhole)
        return Step(hits: hits.sorted { $0.message.date > $1.message.date }, reached: isWhole ? nil : shelves.first { !$0.isWhole }?.messages.first?.date, isWhole: isWhole)
    }

    /// Сначала отвечает по уже прочитанному, потом читает дальше и отвечает после каждой порции.
    public func run(_ query: TextQuery, report: @Sendable (Step) async -> Void) async throws {
        await report(step(query))
        for shelf in shelves where !shelf.isWhole {
            if shelf.dialog == nil {
                let dialog = try await session.texts(shelf.rooms)
                await dialog.observe { [weak shelf] in shelf?.messages = $0 }
                shelf.dialog = dialog
            }
            while !shelf.isWhole {
                try Task.checkCancellation()
                let isStart = try await shelf.dialog?.loadOlder(count: 100) ?? true
                try await Task.sleep(for: .milliseconds(30)) // лента приходит следом за ответом
                shelf.isWhole = isStart
                let now = step(query)
                await report(now)
                if now.hits.count >= Self.enough { return }
            }
        }
    }
}
