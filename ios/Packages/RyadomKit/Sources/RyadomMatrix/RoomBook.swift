import Foundation
import MatrixRustSDK

/// Что изменилось в составе чата с прошлой отправки.
public enum RoomChange: Equatable, Sendable {
    /// В личном чате есть кто-то ещё, или собеседник стал другим.
    case strangers([String])
    /// У личного чата появилось имя.
    case renamed
    /// В группе новые люди, которых добавил не владелец этого телефона.
    case newcomers([String])
}

/// Состав чатов, каким его видели на этом телефоне. Известным считается то, что увидели первым.
final class RoomBook: @unchecked Sendable {
    enum Page: Codable, Equatable { case direct(String), group([String]) }

    private let file: URL
    private let lock = NSLock()
    private var pages: [String: Page]
    /// Добавлены владельцем телефона, но в составе ещё не показались: приглашение возвращается с синхронизацией чуть позже.
    private var expected: [String: Set<String>] = [:]

    init(file: URL) {
        self.file = file
        pages = (try? Data(contentsOf: file)).flatMap { try? JSONDecoder().decode([String: Page].self, from: $0) } ?? [:]
    }

    private func set(_ room: String, _ page: Page) {
        guard pages[room] != page else { return }
        pages[room] = page
        try? JSONEncoder().encode(pages).write(to: file, options: .atomic)
    }

    /// Сверяет состав с известным и запоминает его, если всё в порядке. `others`: все, кроме владельца телефона.
    func check(_ room: String, isGroup: Bool, others: [String]) -> RoomChange? {
        lock.lock(); defer { lock.unlock() }
        switch pages[room] {
        case nil where isGroup: set(room, .group(others.sorted()))
        case nil:
            if others.count > 1 { return .strangers(others) }
            if let peer = others.first { set(room, .direct(peer)) }
        case let .direct(peer)?:
            let extra = others.filter { $0 != peer }
            if !extra.isEmpty { return .strangers(extra) }
            if isGroup { return .renamed }
        case let .group(known)?:
            let mine = expected[room] ?? []
            let new = others.filter { !known.contains($0) && !mine.contains($0) }
            if !new.isEmpty { return .newcomers(new) }
            expected[room] = mine.subtracting(others)
            set(room, .group(others.sorted())) // ушедший и добавленный снова опять будет новым
        }
        return nil
    }

    /// Этих людей добавил сам владелец телефона или подтвердил, что видел их.
    func learn(_ room: String, people: [String]) {
        lock.lock(); defer { lock.unlock() }
        guard case let .group(known)? = pages[room] else { return }
        set(room, .group(Set(known).union(people).sorted()))
    }

    func expect(_ user: String, in room: String) {
        lock.lock(); defer { lock.unlock() }
        expected[room, default: []].insert(user)
    }

    /// Личные чаты с этим человеком.
    func rooms(with user: String) -> [String] {
        lock.lock(); defer { lock.unlock() }
        return pages.filter { $0.value == .direct(user) }.keys.sorted()
    }

    func start(_ room: String, _ page: Page) {
        lock.lock(); defer { lock.unlock() }
        if pages[room] == nil { set(room, page) }
    }
}

extension MatrixSession {
    /// Остальные участники. Список сначала сверяется с сервером: у нового чата сохранённый ещё пуст,
    /// и тогда проверка ключей молча никого бы не проверила. Без связи берётся сохранённый.
    func others(in room: Room, isGroup: Bool) async -> [String] {
        for _ in 0 ..< 15 {
            // Вошедшие и приглашённые: именно они получают ключи сообщений.
            var people = (try? await Self.present(room.members())) ?? []
            if people.isEmpty { people = (try? await Self.present(room.membersNoSync())) ?? [] }
            people.removeAll { $0 == userID }
            if !people.isEmpty || isGroup { return people }
            try? await Task.sleep(for: .milliseconds(200))
        }
        return []
    }

    private static func present(_ list: RoomMembersIterator) -> [String] {
        var people: [String] = []
        while let part = list.nextChunk(chunkSize: 200) { people += part.filter { $0.membership == .join || $0.membership == .invite }.map(\.userId) }
        return people
    }

    func change(in room: Room) async throws -> RoomChange? {
        let isGroup = try await room.roomInfo().isGroup
        return book.check(room.id(), isGroup: isGroup, others: await others(in: room, isGroup: isGroup))
    }

    /// Очереди отдельных чатов SDK переключает только из своего потока, иначе он аварийно завершает приложение.
    /// Слушатель ленты вызывается как раз оттуда.
    private final class Once: TimelineListener, @unchecked Sendable {
        private let lock = NSLock()
        private var work: (() -> Void)?
        init(_ work: @escaping () -> Void) { self.work = work }
        func onUpdate(diff _: [TimelineDiff]) {
            lock.lock(); defer { lock.unlock() }
            work?()
            work = nil
        }
        var isDone: Bool { lock.lock(); defer { lock.unlock() }; return work == nil }
    }

    /// Продолжает отправку неушедшего только там, где состав чата не изменился.
    func resumeQueues() async {
        let all = client.rooms().filter { $0.membership() == .joined }
        let changed = await withTaskGroup(of: String?.self) { group in // одна медленная проверка не держит остальные
            for room in all { group.addTask { if case .some(.some) = try? await self.change(in: room) { room.id() } else { nil } } }
            return await group.reduce(into: Set<String>()) { if let id = $1 { $0.insert(id) } }
        }
        let held = all.filter { changed.contains($0.id()) }, same = all.filter { !changed.contains($0.id()) }
        holding = changed
        resumed = Set(same.map { $0.id() })
        guard !held.isEmpty else { return await client.enableAllSendQueues(enable: true) }
        guard let timeline = try? await held[0].timeline() else { return }
        let once = Once {
            for room in held { room.enableSendQueue(enable: false) }
            for room in same { room.enableSendQueue(enable: true) }
        }
        let handle = await timeline.addListener(listener: once)
        for _ in 0 ..< 40 where !once.isDone { try? await Task.sleep(for: .milliseconds(50)) }
        handle.cancel()
    }

    /// Состав чата разобран: придержанное можно отправлять. Пока хоть один чат придержан, очередь нового чата тоже включается отсюда.
    func release(_ room: String) async { if !holding.isEmpty, !resumed.contains(room) { await resumeQueues() } }

    /// Убирает постороннего из личного чата.
    public func expel(_ user: String, from id: String) async throws {
        guard let room = try client.getRoom(roomId: id) else { throw MatrixError.notReady }
        try await room.kickUser(userId: user, reason: nil)
    }
}
