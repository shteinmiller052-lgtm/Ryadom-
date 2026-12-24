import Foundation
import MatrixRustSDK
import RyadomCore

public struct ChatMessage: Identifiable, Equatable, Sendable {
    public enum Status: Equatable, Sendable { case sending, sent, read, failed(String) }
    public struct Reaction: Equatable, Sendable, Identifiable {
        public let emoji: String
        public let count: Int
        public let isMine: Bool
        public var id: String { emoji }
    }
    public struct Quote: Equatable, Sendable { public let sender, text: String; public let eventID: String? }

    public let id: String
    public let eventID: String?
    public let sender: String
    public let isOwn: Bool
    public let text: String
    public let date: Date
    public let isEdited: Bool
    /// Настоящий текст, а не служебная строка вроде «Сообщение удалено».
    public let isContent: Bool
    public let quote: Quote?
    public let reactions: [Reaction]
    public let attachment: Attachment?
    /// Карточка человека вместо текста.
    public let contact: ContactCard?
    /// Гифка из общей базы вместо текста.
    public let gif: GifLink?
    /// Служебная строка группы вместо сообщения.
    public let event: GroupEvent?
    /// Доля отправленного файла, пока он уходит.
    public let progress: Double?
    public internal(set) var status: Status

    static func text(of type: MessageType) -> String {
        switch type {
        case let .text(content): GifLink(body: content.body) == nil ? content.body : "GIF"
        case let .emote(content): content.body
        case let .notice(content): content.body
        case let .image(content): content.caption ?? StickerID(fileName: content.filename).map(name(of:)) ?? "Фотография"
        case let .video(content): content.caption ?? "Видео"
        case let .audio(content): content.voice != nil ? "Голосовое сообщение" : "Аудио: " + content.filename
        case let .file(content): "Файл: " + content.filename
        case .gallery: "Фотографии"
        case .location: "Местоположение"
        case let .other(_, body): body
        }
    }

    private static func name(of sticker: StickerID) -> String {
        (StickerCatalog.shared?.sticker(sticker).map { $0.emoji + " " } ?? "") + "Стикер"
    }

    static func preview(_ content: TimelineItemContent) -> String {
        guard case let .msgLike(like) = content else { return "" }
        switch like.kind {
        case let .message(message): return text(of: message.msgType)
        case .redacted: return "Сообщение удалено"
        case .unableToDecrypt: return "Сообщение пока не расшифровано"
        default: return "Сообщение"
        }
    }
}

/// Одна комната: лента, отправка, ответы, реакции, правка и удаление.
public final class ChatTimeline: @unchecked Sendable {
    private final class Observer: TimelineListener {
        let f: @Sendable ([TimelineDiff]) -> Void
        init(_ f: @escaping @Sendable ([TimelineDiff]) -> Void) { self.f = f }
        func onUpdate(diff: [TimelineDiff]) { f(diff) }
    }

    public let roomID: String
    private let room: Room
    private let session: MatrixSession
    let timeline: Timeline
    private let isGroup: Bool
    private let queue = DispatchQueue(label: "ryadom.timeline")
    private var items: [TimelineItem] = []
    private var isRestoring = false
    /// Ответы, для которых текст исходного сообщения уже запрошен.
    private var quoted: Set<String> = []
    private var handle: TaskHandle?
    private var observer: (@Sendable ([ChatMessage]) -> Void)?

    init(room: Room, session: MatrixSession, only types: [RoomMessageEventMessageType] = []) async throws {
        self.room = room
        self.session = session
        roomID = room.id()
        isGroup = try await room.roomInfo().isGroup
        timeline = !types.isEmpty ? try await room.timelineWithConfiguration(configuration: .init(
            focus: .live(hideThreadedEvents: false), filter: .onlyMessage(types: types), internalIdPrefix: "part",
            dateDividerMode: .daily, trackReadReceipts: .disabled, reportUtds: false)) : try await room.timeline()
    }

    deinit { handle?.cancel(); pinnedHandle?.cancel() }

    // MARK: Закреплённые

    private var pinned: Timeline?
    private var pinnedItems: [TimelineItem] = []
    private var pinnedHandle: TaskHandle?

    func watch(_ rooms: [String]) async { await session.watch(rooms) }

    /// Закреплённые сообщения приходят отдельной лентой: сами они могут быть давно и в чате ещё не загружены.
    public func observePinned(_ f: @escaping @Sendable ([ChatMessage]) -> Void) async throws {
        let list = try await room.timelineWithConfiguration(configuration: .init(
            focus: .pinnedEvents, filter: .all, internalIdPrefix: "pinned", dateDividerMode: .daily, trackReadReceipts: .disabled, reportUtds: false))
        pinned = list
        pinnedHandle = await list.addListener(listener: Observer { [weak self] diffs in
            guard let self else { return }
            queue.async {
                for diff in diffs { Self.apply(diff, to: &self.pinnedItems) }
                f(self.render(self.pinnedItems).filter { $0.isContent && $0.eventID != nil }) // удалённое и недоступное не показываем
            }
        })
    }

    /// В личном чате закрепляют оба, в группе администраторы.
    public func canPin() async -> Bool { (try? await room.getPowerLevels().canOwnUserPinUnpin()) ?? false }
    public func pin(_ eventID: String, _ isOn: Bool) async throws {
        if isOn { _ = try await timeline.pinEvent(eventId: eventID) } else { _ = try await timeline.unpinEvent(eventId: eventID) }
    }

    public func observe(_ f: @escaping @Sendable ([ChatMessage]) -> Void) async {
        queue.sync { observer = f }
        handle = await timeline.addListener(listener: Observer { [weak self] diffs in self?.apply(diffs) })
    }

    @discardableResult
    public func loadOlder(count: Int = 40) async throws -> Bool { try await timeline.paginateBackwards(numEvents: UInt16(count)) }

    private func apply(_ diffs: [TimelineDiff]) {
        queue.async { [weak self] in
            guard let self else { return }
            let before = items.count
            for diff in diffs { Self.apply(diff, to: &items) }
            // После обрыва связи сервер присылает только последнее, и SDK начинает ленту заново. Возвращаем то, что было на экране.
            if items.count + 1 < before { restore(before) }
            observer?(render(items))
        }
    }

    /// Вызывается в `queue`.
    private func restore(_ count: Int) {
        guard !isRestoring else { return }
        isRestoring = true
        Task { [weak self] in
            for _ in 0 ..< 10 {
                guard let self, let isStart = try? await loadOlder(), !isStart else { break }
                try? await Task.sleep(for: .milliseconds(100))
                if queue.sync(execute: { self.items.count >= min(count, 200) }) { break }
            }
            self?.queue.async { self?.isRestoring = false }
        }
    }

    static func apply(_ diff: TimelineDiff, to items: inout [TimelineItem]) {
        switch diff {
        case let .append(values): items += values
        case .clear: items = []
        case let .pushFront(value): items.insert(value, at: 0)
        case let .pushBack(value): items.append(value)
        case .popFront: if !items.isEmpty { items.removeFirst() }
        case .popBack: _ = items.popLast()
        case let .insert(index, value): items.insert(value, at: Int(index))
        case let .set(index, value): items[Int(index)] = value
        case let .remove(index): items.remove(at: Int(index))
        case let .truncate(length): items = Array(items.prefix(Int(length)))
        case let .reset(values): items = values
        }
    }

    private func render(_ items: [TimelineItem]) -> [ChatMessage] {
        let me = room.ownUserId()
        var messages: [ChatMessage] = []
        var readUpTo: Int?
        var isBeginning = false
        for item in items {
            guard let event = item.asEvent() else { continue }
            if event.readReceipts.keys.contains(where: { $0 != me }) { readUpTo = messages.count } // включая это сообщение
            guard case let .msgLike(like) = event.content else {
                guard isGroup, let change = GroupEvent(event.content) else { continue }
                // Имя, данное при создании, отдельной строкой не показываем.
                if case .renamed = change, isBeginning { isBeginning = false; continue }
                isBeginning = change == .created
                messages.append(ChatMessage(id: roomID + item.uniqueId().id, eventID: nil, sender: event.sender, isOwn: event.isOwn, text: "", date: event.timestamp.date,
                                            isEdited: false, isContent: false, quote: nil, reactions: [], attachment: nil, contact: nil, gif: nil, event: change, progress: nil, status: .sent))
                continue
            }
            isBeginning = false
            var edited = false, isContent = false, attachment: Attachment?, contact: ContactCard?, gif: GifLink?
            let text: String
            switch like.kind {
            case let .message(message):
                text = ChatMessage.text(of: message.msgType)
                edited = message.isEdited
                isContent = true
                attachment = Attachment(message.msgType)
                if case let .text(content) = message.msgType {
                    contact = ContactCard(body: content.body, html: content.formatted?.body)
                    gif = GifLink(body: content.body)
                }
            case .redacted: text = "Сообщение удалено"
            case .unableToDecrypt: text = "Сообщение пока не расшифровано"
            default: text = "Это сообщение не поддерживается"
            }
            var eventID: String?
            if case let .eventId(id) = event.eventOrTransactionId { eventID = id }
            var quote: ChatMessage.Quote?
            if let reply = like.inReplyTo {
                if case let .ready(content, sender, _, _, _) = reply.event() {
                    quote = .init(sender: sender, text: ChatMessage.preview(content), eventID: reply.eventId())
                } else {
                    quote = .init(sender: "", text: "Сообщение", eventID: reply.eventId()) // исходное ещё не загружено
                    if let eventID, quoted.insert(eventID).inserted { Task { [timeline] in try? await timeline.fetchDetailsForEvent(eventId: eventID) } }
                }
            }
            let status: ChatMessage.Status = switch event.localSendState {
            case .notSentYet: .sending
            // Нет связи: сообщение уйдёт само, когда она вернётся.
            case .sendingFailed(_, isRecoverable: true): .sending
            case let .sendingFailed(error, _): .failed(Self.explain(error))
            case .sent, nil: .sent
            }
            var progress: Double?
            if case let .notSentYet(upload?) = event.localSendState, upload.progress.total > 0 { progress = Double(upload.progress.current) / Double(upload.progress.total) }
            messages.append(ChatMessage(
                id: roomID + item.uniqueId().id, eventID: eventID, sender: event.sender, isOwn: event.isOwn, text: text, date: event.timestamp.date,
                isEdited: edited, isContent: isContent, quote: quote,
                reactions: event.reactions.map { r in .init(emoji: r.key, count: r.senders.count, isMine: r.senders.contains { $0.senderId == me }) },
                attachment: attachment, contact: contact, gif: gif, event: nil, progress: progress, status: status))
        }
        if let readUpTo {
            for i in messages.indices where i <= readUpTo && messages[i].isOwn && messages[i].status == .sent { messages[i].status = .read }
        }
        return messages
    }

    static func explain(_ error: QueueWedgeError) -> String {
        switch error {
        case .insecureDevices: "Не отправлено: у собеседника есть неподтверждённое устройство."
        case .identityViolations: "Не отправлено: ключ безопасности собеседника изменился. Сверьте его голосом."
        case .crossVerificationRequired: "Не отправлено: сначала подтвердите этот телефон ключом восстановления."
        case .expiredAccessToken: "Не отправлено: доступ этого телефона отозван."
        case .missingMediaContent, .invalidMimeType: "Не отправлено: файл повреждён."
        case .genericApiError: "Не отправлено. Проверьте интернет и повторите."
        }
    }

    // MARK: Действия

    private func content(_ text: String) throws -> RoomMessageEventContentWithoutRelation {
        try messageEventContentNew(msgtype: .text(content: .init(body: text, formatted: nil)))
    }

    /// Чат мог потерять шифрование, а собеседник сменить ключ только при вмешательстве,
    /// поэтому проверяем и то и другое перед каждой отправкой.
    func requireEncryption() async throws {
        guard room.encryptionState() == .encrypted else { throw MatrixError.notEncrypted }
        if let change = try await change() { throw MatrixError.roomChanged(change) }
        await session.release(roomID)
        if let user = await changedIdentities().first {
            throw MatrixError.untrustedIdentity((try? await room.memberDisplayName(userId: user)) ?? "собеседник")
        }
        // Сообщение без ключей получателя ушло бы, но прочитать его он не смог бы уже никогда.
        // В группу таких людей не добавляют, и ждать там некого.
        if isGroup { return }
        for user in await others() where await session.lacksKeys(user) { throw MatrixError.peerNotReady }
    }

    private func others() async -> [String] { await session.others(in: room, isGroup: isGroup) }

    /// Кто появился в чате с прошлой отправки. Пока это не разобрано, ничего не отправляется.
    public func change() async throws -> RoomChange? { try await session.change(in: room) }
    /// Новых людей группы увидели и согласны писать дальше.
    public func acceptNewcomers(_ people: [String]) { session.book.learn(roomID, people: people) }
    public func expel(_ user: String) async throws { try await session.expel(user, from: roomID) }

    /// Участники, чей ключ безопасности стал другим. Без сети сверка идёт по сохранённым данным.
    public func changedIdentities() async -> [String] {
        var changed: [String] = []
        for user in await others() where (try? await session.hasChangedIdentity(user)) == true { changed.append(user) }
        return changed
    }

    public func send(_ text: String, replyTo eventID: String? = nil) async throws { try await send(content(text), replyTo: eventID) }
    public func send(_ card: ContactCard, replyTo eventID: String? = nil) async throws {
        try await send(messageEventContentFromHtml(body: card.body, htmlBody: card.html), replyTo: eventID)
    }

    private func send(_ content: RoomMessageEventContentWithoutRelation, replyTo eventID: String?) async throws {
        try await requireEncryption()
        if let eventID { _ = try await timeline.sendReply(msg: content, eventId: eventID) } else { _ = try await timeline.send(msg: content) }
    }

    private func sendHandle(_ id: String) throws -> SendHandle {
        let event = queue.sync { items.first { roomID + $0.uniqueId().id == id }?.asEvent() }
        guard let handle = event?.lazyProvider.getSendHandle() else { throw MatrixError.notReady }
        return handle
    }

    /// Неотправленное сообщение держит за собой все следующие, поэтому его можно повторить или убрать.
    public func resend(_ messageID: String) async throws {
        try await requireEncryption()
        try await sendHandle(messageID).tryResend()
    }

    public func discard(_ messageID: String) async throws { _ = try await sendHandle(messageID).abort() }

    public func edit(_ eventID: String, text: String) async throws {
        try await requireEncryption()
        try await timeline.edit(eventOrTransactionId: .eventId(eventId: eventID), newContent: .roomMessage(content: content(text)))
    }

    public func delete(_ eventID: String) async throws {
        try await timeline.redactEvent(eventOrTransactionId: .eventId(eventId: eventID), reason: nil)
    }

    public func react(_ eventID: String, emoji: String) async throws {
        _ = try await timeline.toggleReaction(itemId: .eventId(eventId: eventID), key: emoji)
    }

    public func markRead() async { try? await timeline.markAsRead(receiptType: .read) }
}
