import RyadomCore
import SwiftUI

/// Сообщает серверу, что приложение открыто на экране, и узнаёт то же о людях, которых сейчас видно.
@MainActor @Observable
final class Presence {
    private var seen: [String: Seen] = [:]
    @ObservationIgnored private var watched: [String: Int] = [:]
    @ObservationIgnored private var loop: Task<Void, Never>?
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
        // Пара секунд после ухода с экрана: иначе остальные ещё минуту видели бы «в сети».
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
        if loop != nil { await tell(true) }
        while !Task.isCancelled { try? await Task.sleep(for: .seconds(3600)) }
    }

    private func tell(_ isActive: Bool) async {
        #if DEBUG
        if Demo.isOn { return }
        #endif
        guard oldServerUntil < .now, let gate else { return }
        let ask = isActive ? Array(watched.keys) : []
        do {
            let answer = try await gate().presence(isActive: isActive, ask: ask)
            for user in ask { seen[user] = answer.first { $0.userId == user } }
        } catch let error as GateError where error.code == "http_404" { oldServerUntil = .now + 86400 } catch {}
    }
}

/// «в сети» или когда человек был в сети. Если сказать нечего, места не занимает.
struct SeenLabel: View {
    @Environment(AppModel.self) private var model
    let user: String

    var body: some View {
        TimelineView(.periodic(from: .now, by: 30)) { time in
            if let seen = model.presence.of(user), let text = seen.text(now: time.date) {
                Text(text).foregroundStyle(seen.online ? Color.link : .dim).lineLimit(1)
            }
        }
    }
}
