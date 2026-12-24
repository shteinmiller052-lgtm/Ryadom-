import Foundation
import MatrixRustSDK
import RyadomCore

/// Вложение, найденное в переписке.
struct FoundMedia: Sendable {
    let eventID: String
    let date: Date
    let isOwn: Bool
    /// `nil`, если сообщение удалили.
    let item: Attachment?
}

extension Attachment {
    /// Номера файла и миниатюры на сервере.
    public var mediaIDs: [String] {
        [source, thumbnail].compactMap { $0 }.compactMap { json in
            guard let source = try? MediaSource.fromJson(json: json), let url = URL(string: source.url()), url.scheme == "mxc" else { return nil }
            return url.lastPathComponent
        }
    }
}

extension MatrixSession {
    private final class Collector: TimelineListener, @unchecked Sendable {
        private let lock = NSLock()
        private var items: [TimelineItem] = []
        private var isFilled = false
        func onUpdate(diff: [TimelineDiff]) {
            lock.lock(); defer { lock.unlock() }
            for one in diff { ChatTimeline.apply(one, to: &items) }
            isFilled = true
        }
        var events: [EventTimelineItem]? { lock.lock(); defer { lock.unlock() }; return isFilled ? items.compactMap { $0.asEvent() } : nil }
    }

    /// Вложения комнаты начиная с даты. `isWhole` ложно, если что-то ещё не расшифровано или не загрузилось.
    func media(in roomID: String, since: Date) async throws -> (found: [FoundMedia], isWhole: Bool) {
        guard let room = try client.getRoom(roomId: roomID), room.membership() == .joined else { return ([], true) }
        let timeline = try await room.timeline(), collector = Collector()
        let handle = await timeline.addListener(listener: collector)
        defer { handle.cancel() }
        for _ in 0 ..< 20 where collector.events == nil { try await Task.sleep(for: .milliseconds(50)) }
        var isWhole = false
        for _ in 0 ..< 40 {
            if let first = collector.events?.first, first.timestamp.date < since { isWhole = true; break }
            let isStart = try await timeline.paginateBackwards(numEvents: 50)
            try await Task.sleep(for: .milliseconds(100)) // загруженное приходит слушателю чуть позже
            if isStart { isWhole = true; break }
        }
        var found: [FoundMedia] = []
        for event in collector.events ?? [] where event.timestamp.date >= since {
            guard case let .eventId(id) = event.eventOrTransactionId, case let .msgLike(like) = event.content else { continue }
            switch like.kind {
            case let .message(message):
                if let item = Attachment(message.msgType) { found.append(.init(eventID: id, date: event.timestamp.date, isOwn: event.isOwn, item: item)) }
            case .redacted: found.append(.init(eventID: id, date: event.timestamp.date, isOwn: event.isOwn, item: nil))
            case .unableToDecrypt: isWhole = false
            default: break
            }
        }
        return (found, isWhole)
    }
}

/// Держит вложения на самом телефоне: сервер хранит их недолго. Сам находит новые, скачивает и сообщает серверу,
/// что файл сохранён. В личном чате сервер стирает файл, когда так сделали все телефоны обоих собеседников.
public actor MediaKeeper {
    public struct Conditions: Sendable {
        /// Wi-Fi или другая сеть без платы за трафик.
        public var isCheap: @Sendable () -> Bool
        /// Свободное место, `nil`, если неизвестно.
        public var freeSpace: @Sendable () -> Int64?
        /// Такой стикер уже есть в приложении, и скачивать его незачем.
        public var hasSticker: @Sendable (StickerID) -> Bool
        public init(isCheap: @escaping @Sendable () -> Bool, freeSpace: @escaping @Sendable () -> Int64?, hasSticker: @escaping @Sendable (StickerID) -> Bool) {
            self.isCheap = isCheap
            self.freeSpace = freeSpace
            self.hasSticker = hasSticker
        }
    }

    private struct Entry: Codable {
        let item: String
        let media: [String]
        let date: Date
        var isSaved = false
        var isAnnounced = false
    }

    private struct Journal: Codable {
        var entries: [String: Entry] = [:] // по номеру сообщения
        var sent: [String: [String]] = [:] // собеседник и файлы, о которых сервер ещё не знает
        var saved: [String] = []
        var deleted: [String] = []
        /// Прежний сервер этих запросов не понимает, спрашиваем его раз в сутки.
        var serverIsOldUntil: Date?
        var hasSeenAll = false
    }

    /// До этого размера скачиваем в любой сети.
    static let small: Int64 = 20 << 20
    /// Большое ждёт Wi-Fi, но не дольше этого: через неделю на сервере его не будет.
    static let patience: TimeInterval = 5 * 86400
    private static let reserve: Int64 = 300 << 20

    public nonisolated let folder: URL
    private let conditions: Conditions
    private var journal: Journal
    private var scanned: [String: Date] = [:]
    /// Недоделанные чаты, например большое видео без Wi-Fi, проверяем не чаще раза в минуту.
    private var tried: [String: (date: Date?, at: Date)] = [:]
    private var isBusy = false
    private var next: (MatrixSession, GateClient, [ChatSummary])?
    /// Меняется при выходе: начатая работа больше ничего не записывает.
    private var generation = 0
    /// Места на телефоне не хватает, и новые вложения не сохраняются.
    public private(set) var isFull = false

    private var file: URL { folder.appendingPathComponent("journal.json") }

    public init(folder: URL, conditions: Conditions) {
        self.folder = folder
        self.conditions = conditions
        journal = (try? Data(contentsOf: folder.appendingPathComponent("journal.json"))).flatMap { try? JSONDecoder().decode(Journal.self, from: $0) } ?? Journal()
    }

    private func write() throws {
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try JSONEncoder().encode(journal).write(to: file, options: .atomic)
    }

    public static func thumbnail(_ item: Attachment, in folder: URL) -> URL { folder.appendingPathComponent(item.id + ".thumb") }

    // MARK: Работа

    /// Проверяет чаты, где что-то изменилось. Вызовы во время работы складываются в один следующий.
    public func look(_ chats: [ChatSummary], session: MatrixSession, gate: GateClient) async {
        next = (session, gate, chats)
        guard !isBusy else { return }
        isBusy = true
        defer { isBusy = false }
        while let (session, gate, chats) = next {
            next = nil
            let mine = generation
            var isWhole = true
            for chat in chats where scanned[chat.id] != chat.date ?? .distantPast {
                if let last = tried[chat.id], last.date == chat.date, Date().timeIntervalSince(last.at) < 60 { isWhole = false; continue }
                let isDone = await check(chat, session: session, mine: mine)
                guard mine == generation else { break }
                if isDone { scanned[chat.id] = chat.date ?? .distantPast; tried[chat.id] = nil } else { tried[chat.id] = (chat.date, Date()); isWhole = false }
            }
            guard mine == generation else { continue }
            if isWhole, !chats.isEmpty { journal.hasSeenAll = true }
            await report(gate, mine: mine)
        }
    }

    private func check(_ chat: ChatSummary, session: MatrixSession, mine: Int) async -> Bool {
        // Первый раз смотрим за месяц, потом каждый запуск за неделю с запасом, а дальше только свежее.
        let week = Date().addingTimeInterval(journal.hasSeenAll ? -8 * 86400 : -30 * 86400)
        let since = max(week, scanned[chat.id].map { $0.addingTimeInterval(-86400) } ?? week)
        var isDone = true
        for room in chat.rooms {
            guard let result = try? await session.media(in: room, since: since), mine == generation else { return false }
            if !result.isWhole { isDone = false }
            for found in result.found.reversed() { // свежее важнее
                if !(await take(found, peer: chat.groupSize == nil ? chat.peerID : nil, session: session, mine: mine)) { isDone = false }
                guard mine == generation else { return false }
            }
        }
        return isDone
    }

    private func take(_ found: FoundMedia, peer: String?, session: MatrixSession, mine: Int) async -> Bool {
        guard let item = found.item else { erase(found.eventID); return true }
        var entry = journal.entries[found.eventID] ?? Entry(item: item.id, media: item.mediaIDs, date: found.date)
        if found.isOwn, !entry.isAnnounced, let peer {
            journal.sent[peer, default: []] += entry.media
            entry.isAnnounced = true
            journal.entries[found.eventID] = entry
            try? write()
        }
        guard !entry.isSaved else { return true }
        if item.sticker.map(conditions.hasSticker) != true {
            let size = item.size ?? 0
            guard size <= Self.small || conditions.isCheap() || Date().timeIntervalSince(found.date) > Self.patience else { return false }
            if let free = conditions.freeSpace(), free < size + Self.reserve { isFull = true; return false }
            do {
                try await session.saveThumbnail(of: item, to: folder)
                _ = try await session.download(item, to: folder, fromCache: found.isOwn)
            } catch MatrixError.mediaGone {
                return true // сервер его уже стёр, повторять незачем
            } catch { return false }
            guard mine == generation else { return false }
            // Пока качали, сообщение могли удалить.
            if journal.deleted.contains(where: entry.media.contains) { remove(entry); return true }
        }
        isFull = false
        entry.isSaved = true
        journal.entries[found.eventID] = entry
        if peer != nil { journal.saved += entry.media }
        do { try write() } catch { return false } // без записи в журнале серверу ничего не говорим
        return true
    }

    // MARK: Удаление

    private func remove(_ entry: Entry) {
        // Тот же файл может быть и в другом сообщении.
        guard !journal.entries.values.contains(where: { $0.item == entry.item }) else { return }
        try? FileManager.default.removeItem(at: folder.appendingPathComponent(entry.item))
        try? FileManager.default.removeItem(at: folder.appendingPathComponent(entry.item + ".thumb"))
    }

    private func erase(_ eventID: String) {
        guard let entry = journal.entries.removeValue(forKey: eventID) else { return }
        remove(entry)
        try? write()
    }

    /// «Удалить у всех» своё сообщение: файл сразу исчезает и здесь, и на сервере.
    public func delete(_ item: Attachment, eventID: String, gate: GateClient) async {
        journal.deleted += item.mediaIDs
        journal.entries[eventID] = nil
        remove(Entry(item: item.id, media: item.mediaIDs, date: Date()))
        try? write()
        await report(gate, mine: generation)
    }

    /// Выход из учётной записи.
    public func wipe() {
        generation += 1
        next = nil
        journal = Journal()
        scanned = [:]
        tried = [:]
        isFull = false
        try? FileManager.default.removeItem(at: folder)
    }

    // MARK: Сервер

    private func report(_ gate: GateClient, mine: Int) async {
        if let until = journal.serverIsOldUntil, until > Date() { return }
        journal.serverIsOldUntil = nil
        /// `true`: ответ получен, повторять не нужно.
        func deliver(_ ids: [String], _ call: ([String]) async throws -> Void) async -> Bool {
            do { try await call(ids); return true } catch let error as GateError {
                if error.code == "http_404" { journal.serverIsOldUntil = Date().addingTimeInterval(86400); return false }
                // Постоянный отказ, например человека удалили. Файл сотрётся по сроку.
                return error.code == "not_found" || error.code == "bad_request"
            } catch { return false }
        }
        while let part = Self.batch(journal.deleted) {
            guard await deliver(part, gate.mediaDelete), mine == generation else { return finish(mine) }
            journal.deleted.removeAll(where: part.contains)
        }
        for peer in journal.sent.keys.sorted() {
            while let part = Self.batch(journal.sent[peer] ?? []) {
                guard await deliver(part, { try await gate.mediaSent($0, to: peer) }), mine == generation else { return finish(mine) }
                journal.sent[peer]?.removeAll(where: part.contains)
            }
            journal.sent[peer] = nil
        }
        while let part = Self.batch(journal.saved) {
            guard await deliver(part, gate.mediaSaved), mine == generation else { return finish(mine) }
            journal.saved.removeAll(where: part.contains)
        }
        finish(mine)
    }

    private static func batch(_ ids: [String]) -> [String]? { ids.isEmpty ? nil : Array(ids.prefix(100)) }
    private func finish(_ mine: Int) { if mine == generation { try? write() } }
}
