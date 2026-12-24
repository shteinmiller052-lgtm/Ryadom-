import Foundation

/// Один файл скачивается один раз, даже если его ждут и экран, и фоновое сохранение: ход загрузки видят оба.
actor Downloads {
    typealias Report = @Sendable (Double) -> Void
    private var running: [String: Task<URL, Error>] = [:]
    private var watchers: [String: [Report]] = [:]
    private var shares: [String: Double] = [:]
    private var urgent = 0

    func run(_ id: String, isUrgent: Bool, progress: @escaping Report, work: @escaping @Sendable (@escaping Report) async throws -> URL) async throws -> URL {
        if isUrgent { urgent += 1 }
        defer { if isUrgent { urgent -= 1 } }
        while !isUrgent, urgent > 0, running[id] == nil { try await Task.sleep(for: .milliseconds(300)) }
        watchers[id, default: []].append(progress)
        if let share = shares[id] { progress(share) }
        if let task = running[id] { return try await task.value }
        let task = Task { try await work { [weak self] share in Task { await self?.tell(id, share) } } }
        running[id] = task
        defer { running[id] = nil; watchers[id] = nil; shares[id] = nil }
        return try await task.value
    }

    private func tell(_ id: String, _ share: Double) {
        guard running[id] != nil else { return }
        shares[id] = share
        for watcher in watchers[id] ?? [] { watcher(share) }
    }
}
