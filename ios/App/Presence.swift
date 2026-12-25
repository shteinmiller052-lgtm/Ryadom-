import RyadomCore
import SwiftUI

/// Сообщает серверу, что приложение открыто на экране, и узнаёт то же о людях, которых сейчас видно.
@MainActor @Observable
final class Presence {
    private var seen: [String: Seen] = [:]
    @ObservationIgnored private var watched: [String: Int] = [:]
    @ObservationIgnored private var loop: Task<Void, Never>?
    @ObservationIgnored private var soon: Task<Void, Never>?
    /// Прежний сервер этого запроса не знает, спрашиваем его раз в сутки.
    @ObservationIgnored private var oldServerUntil = Date.distantPast
    @ObservationIgnored var gate: (() async throws -> GateClient)?

    func of(_ user: String) -> Seen? {
        #if DEBUG
        if Demo.isOn { return Demo.seen[user] }
        #endif
        return seen[user]
    }

    func start() {
        guard loop == nil else { return }
        loop = Task {
            while !Task.isCancelled {
                await tell(true)
                try? await Task.sleep(for: .seconds(20))
            }
        }
    }

    func stop() {
        guard loop != nil else { return }
        loop?.cancel()
        loop = nil
        // Пара секунд после ухода с экрана: иначе остальные ещё минуту видели бы «онлайн».
        var ticket = UIBackgroundTaskIdentifier.invalid
        func end() { UIApplication.shared.endBackgroundTask(ticket); ticket = .invalid }
        ticket = UIApplication.shared.beginBackgroundTask { MainActor.assumeIsolated { end() } }
        Task {
            await tell(false)
            end()
        }
    }

    func forget() { seen = [:] }

    /// Следит за человеком, пока экран с ним открыт.
    func watch(_ user: String) async {
        watched[user, default: 0] += 1
        defer { watched[user] = watched[user].flatMap { $0 > 1 ? $0 - 1 : nil } }
        refresh()
        while !Task.isCancelled { try? await Task.sleep(for: .seconds(3600)) }
    }

    /// Список контактов открывает много строк сразу, а запрос на них уходит один.
    private func refresh() {
        guard loop != nil, soon == nil else { return }
        soon = Task {
            try? await Task.sleep(for: .milliseconds(150))
            soon = nil
            if loop != nil { await tell(true) }
        }
    }

    private func tell(_ isActive: Bool) async {
        #if DEBUG
        if Demo.isOn { return }
        #endif
        guard oldServerUntil < .now, let gate else { return }
        let ask = isActive ? Array(watched.keys.prefix(200)) : []
        do {
            let answer = try await gate().presence(isActive: isActive, ask: ask)
            for user in ask { seen[user] = answer.first { $0.userId == user } }
        } catch let error as GateError where error.code == "http_404" { oldServerUntil = .now + 86400 } catch {}
    }
}

/// Под именем в чате: «онлайн» или когда человек был. Если сказать нечего, места не занимает.
struct SeenLabel: View {
    @Environment(AppModel.self) private var model
    let user: String
    @State private var tick = 0

    // Без TimelineView: в шапке чата она с каждым обновлением начинала бы отсчёт заново и обновляла шапку снова.
    var body: some View {
        ZStack {
            if let seen = model.presence.of(user), let text = seen.text(isShort: true) {
                Text(text).foregroundStyle(seen.online ? Color.link : .dim).lineLimit(1).id(tick)
            }
        }
        .task {
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(30))
                tick += 1
            }
        }
    }
}

/// Зелёный кружок на фото, пока человек онлайн.
struct OnlineDot: View {
    @Environment(AppModel.self) private var model
    let user: String

    var body: some View {
        if model.isOnline(user) {
            Circle().fill(Color.online).frame(width: 10, height: 10)
                .padding(2).background(Color.canvas, in: Circle())
                .offset(x: 2, y: 2)
                .accessibilityHidden(true)
        }
    }
}

extension AppModel {
    /// Без связи прежний ответ сервера уже ничего не значит.
    func isOnline(_ user: String) -> Bool { link == .online && presence.of(user)?.online == true }
}
