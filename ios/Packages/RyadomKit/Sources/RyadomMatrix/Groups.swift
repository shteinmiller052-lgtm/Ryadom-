import Foundation
import MatrixRustSDK
import RyadomCore

/// Группа. От личного чата её отличает имя: у личных чатов имени комнаты нет никогда. Версия Android отличает так же.
/// Имя, фото и состав сервер видит открыто, сообщения нет.
public struct GroupInfo: Equatable, Sendable {
    public struct Person: Identifiable, Equatable, Sendable {
        public let id: String
        public let isAdmin: Bool
        /// Приглашение ещё не принято: телефон этого человека не был в сети.
        public let isWaiting: Bool
        /// Мне можно удалить этого человека или забрать у него права.
        public let isBelowMe: Bool

        public init(id: String, isAdmin: Bool, isWaiting: Bool, isBelowMe: Bool) {
            self.id = id
            self.isAdmin = isAdmin
            self.isWaiting = isWaiting
            self.isBelowMe = isBelowMe
        }
    }

    public let id: String
    public let name: String
    public let people: [Person]
    public let canManage: Bool

    public init(id: String, name: String, people: [Person], canManage: Bool) {
        self.id = id
        self.name = name
        self.people = people
        self.canManage = canManage
    }
}

/// Служебная строка в ленте группы. Кто это сделал, написано в `sender` сообщения.
public enum GroupEvent: Equatable, Sendable {
    case created
    case added(String), removed(String), left
    case renamed(String), photo(isSet: Bool)
    case admin(String, isOn: Bool)
}

extension RoomInfo {
    var isGroup: Bool { rawName?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false }
}

private extension PowerLevel {
    var number: Int64 {
        switch self {
        case .infinite: .max // создатель группы
        case let .value(value): value
        }
    }
}

extension MatrixSession {
    private static let adminLevel: Int64 = 100

    private func group(room id: String) throws -> Room {
        guard let room = try client.getRoom(roomId: id) else { throw MatrixError.notReady }
        return room
    }

    /// Добавляют только тех, у кого уже есть ключи: иначе первые сообщения они бы не прочитали никогда.
    private func requireKeys(_ people: [String]) async throws {
        for user in people {
            if await lacksKeys(user) { throw MatrixError.memberNotReady(user) }
            if try await hasChangedIdentity(user) { throw MatrixError.memberChangedKey(user) }
        }
    }

    /// - Returns: номер группы и те, кого сервер пока не дал пригласить. Их добавляют позже, сама группа уже есть.
    public func createGroup(name: String, people: [String], photo: Data?) async throws -> (id: String, missing: [String]) {
        let name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty else { throw MatrixError.emptyName }
        try await requireKeys(people)
        // Без этих прав приглашать новых мог бы любой участник: так Synapse настраивает закрытые комнаты.
        let powers = PowerLevels(usersDefault: 0, eventsDefault: 0, stateDefault: 50, ban: 50, kick: 50, redact: 50, invite: 50, notifications: nil, users: [:], events: [
            "m.room.name": 50, "m.room.avatar": 50, "m.room.topic": 50, "m.room.canonical_alias": 50, "m.room.power_levels": 100,
            "m.room.history_visibility": 100, "m.room.encryption": 100, "m.room.server_acl": 100, "m.room.tombstone": 150,
        ])
        let id = try await client.createRoom(request: .init(
            name: name, isEncrypted: true, isDirect: false, visibility: .private, preset: .privateChat, invite: [],
            powerLevelContentOverride: powers, historyVisibilityOverride: .invited))
        let room = try await client.awaitRoomRemoteEcho(roomId: id)
        book.start(id, .group([]))
        // Группа уже есть. Если фото не загрузится, его можно поставить позже.
        if let photo { try? await room.uploadAvatar(mimeType: "image/jpeg", data: photo, mediaInfo: nil) }
        // Приглашения по одному: из-за одного отказа не сорвётся вся группа, а список любой длины сервер примет.
        var missing: [String] = []
        for user in people { do { try await invite(user, to: room) } catch { missing.append(user) } }
        return (id, missing)
    }

    public func groupInfo(_ id: String) async throws -> GroupInfo {
        let room = try group(room: id)
        let info = try await room.roomInfo()
        // Без связи показываем сохранённый состав.
        let list: RoomMembersIterator
        do { list = try await room.members() } catch { list = try await room.membersNoSync() }
        var members: [RoomMember] = []
        while let part = list.nextChunk(chunkSize: 200) { members += part }
        members = members.filter { $0.membership == .join || $0.membership == .invite }
        let mine = members.first { $0.userId == userID }?.powerLevel.number ?? 0
        let people = members.map { person in
            GroupInfo.Person(id: person.userId, isAdmin: person.powerLevel.number >= Self.adminLevel, isWaiting: person.membership == .invite,
                             isBelowMe: person.userId != userID && person.powerLevel.number < mine)
        }
        return GroupInfo(id: id, name: info.rawName ?? "", people: people, canManage: mine >= Self.adminLevel)
    }

    public func add(_ people: [String], to id: String) async throws {
        try await requireKeys(people)
        let room = try group(room: id)
        for user in people { try await invite(user, to: room) }
    }

    /// Приглашая многих подряд, можно упереться в ограничение сервера: короткую паузу пережидаем.
    private func invite(_ user: String, to room: Room) async throws {
        for attempt in 0 ..< 12 {
            do {
                try await room.inviteUserById(userId: user)
                book.learn(room.id(), people: [user])
                return
            } catch let ClientError.MatrixApi(kind: .limitExceeded(pause), _, _, _) where attempt < 11 && pause ?? 0 <= 10000 {
                try await Task.sleep(for: .milliseconds(Int(pause ?? 1000) + 100))
            }
        }
    }

    /// После удаления телефоны сами меняют ключ группы, и новые сообщения удалённый не прочитает.
    public func remove(_ user: String, from id: String) async throws { try await group(room: id).kickUser(userId: user, reason: nil) }

    public func renameGroup(_ id: String, to name: String) async throws {
        let name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty else { throw MatrixError.emptyName } // без имени группа превратилась бы в личный чат
        try await group(room: id).setName(name: name)
    }

    public func setGroupPhoto(_ id: String, _ jpeg: Data?) async throws {
        let room = try group(room: id)
        if let jpeg { try await room.uploadAvatar(mimeType: "image/jpeg", data: jpeg, mediaInfo: nil) } else { try await room.removeAvatar() }
    }

    public func groupPhotoAddress(_ id: String) async throws -> String? {
        let address = try await group(room: id).roomInfo().avatarUrl
        return address?.isEmpty == false ? address : nil
    }

    public func setAdmin(_ user: String, _ on: Bool, in id: String) async throws {
        try await group(room: id).updatePowerLevelsForUsers(updates: [.init(userId: user, powerLevel: on ? Self.adminLevel : 0)])
    }

    /// Группа не должна остаться без администратора: добавить или удалить кого-то стало бы невозможно.
    public func leaveGroup(_ id: String) async throws {
        let info = try await groupInfo(id), others = info.people.filter { $0.id != userID }
        if info.canManage, !others.isEmpty, !others.contains(where: { $0.isAdmin && !$0.isWaiting }) { throw MatrixError.lastAdmin }
        try await group(room: id).leave()
    }
}

extension GroupEvent {
    /// `nil`: показывать нечего, например вход по уже показанному приглашению.
    init?(_ content: TimelineItemContent) {
        switch content {
        case let .roomMembership(user, _, change, _):
            switch change {
            case .invited: self = .added(user)
            case .left, .invitationRejected: self = .left
            case .kicked, .banned, .kickedAndBanned, .invitationRevoked: self = .removed(user)
            default: return nil
            }
        case let .state(_, state):
            switch state {
            case .roomCreate: self = .created
            case let .roomName(name?): self = .renamed(name)
            case let .roomAvatar(url): self = .photo(isSet: url?.isEmpty == false)
            case let .roomPowerLevels(_, _, users, previous?, _, _):
                let level = 100
                let new = Set(users.filter { $0.value >= level }.keys), old = Set(previous.filter { $0.value >= level }.keys)
                if let user = new.subtracting(old).first { self = .admin(user, isOn: true) } else if let user = old.subtracting(new).first { self = .admin(user, isOn: false) } else { return nil }
            default: return nil
            }
        default: return nil
        }
    }
}
