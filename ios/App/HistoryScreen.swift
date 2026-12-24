import RyadomCore
import RyadomMatrix
import SwiftUI

/// Ход поиска по переписке. Прочитанное остаётся в памяти, пока поиск открыт.
@MainActor @Observable
final class HistoryFinder {
    private(set) var hits: [HistorySearch.Hit] = []
    private(set) var isLooking = false
    /// Просмотрено не всё: найденного уже много.
    private(set) var hasMore = false
    private(set) var query: TextQuery?
    @ObservationIgnored private var search: HistorySearch?

    /// Вызывать из `.task(id:)`: новый запрос отменяет прежний.
    func look(_ text: String, chats: [[String]], _ model: AppModel) async {
        guard let query = TextQuery(text) else { return clear() }
        do {
            isLooking = true
            try await Task.sleep(for: .milliseconds(500)) // ждём, пока человек допишет
            self.query = query
            #if DEBUG
            if Demo.isOn {
                hits = chats.flatMap { rooms in Demo.messages(in: rooms[0]).filter { $0.searchable.map(query.matches) == true }.map { .init(rooms: rooms, message: $0) } }.sorted { $0.message.date > $1.message.date }
                isLooking = false
                return
            }
            #endif
            try await more(chats, model)
        } catch is CancellationError {} catch {
            isLooking = false
            hasMore = true // связь вернётся, и можно продолжить
        }
    }

    func more(_ chats: [[String]], _ model: AppModel) async throws {
        guard let query else { return }
        isLooking = true
        if search == nil { search = HistorySearch(try await model.connect().0, chats: chats) }
        guard let search else { return }
        try await search.run(query) { step in await self.show(step, for: query) }
        try Task.checkCancellation()
        isLooking = false
    }

    private func show(_ step: HistorySearch.Step, for query: TextQuery) {
        guard self.query == query, !Task.isCancelled else { return }
        hits = step.hits
        hasMore = !step.isWhole
    }

    private func clear() {
        hits = []
        query = nil
        isLooking = false
        hasMore = false
    }

    /// Поиск закрыли: прочитанная переписка в памяти больше не нужна.
    func close() {
        clear()
        search = nil
    }
}

/// Поиск внутри одного чата.
struct HistoryScreen: View {
    @Environment(AppModel.self) private var model
    @State private var finder = HistoryFinder()
    @State private var text = ""
    let rooms: [String]

    var body: some View {
        List { HistoryRows(finder: finder, chats: [rooms], showsChat: false) }
            .listStyle(.plain).clearList()
            .overlay {
                if finder.query == nil {
                    ContentUnavailableView("Что найти?", systemImage: "magnifyingglass", description: Text("Можно ввести часть слова. Поиск идёт на этом телефоне, сервер запроса не видит."))
                } else if finder.hits.isEmpty, !finder.isLooking, !finder.hasMore { ContentUnavailableView("Ничего не нашли", systemImage: "magnifyingglass") }
            }
            .background(Backdrop())
            .navigationTitle("Поиск по переписке").navigationBarTitleDisplayMode(.inline)
            .searchable(text: $text, placement: .navigationBarDrawer(displayMode: .always), prompt: "Слово или его часть")
            .autocorrectionDisabled()
            .task(id: text) { await finder.look(text, chats: [rooms], model) }
    }
}

/// Найденные сообщения и ход поиска: строки для списка.
struct HistoryRows: View {
    @Environment(AppModel.self) private var model
    @State private var next: Task<Void, Never>?
    let finder: HistoryFinder
    let chats: [[String]]
    let showsChat: Bool

    var body: some View {
        if let query = finder.query {
            ForEach(finder.hits) { hit in
                Button { if let id = hit.message.eventID { model.show(id, in: hit.rooms) } } label: { HistoryRow(hit: hit, query: query, showsChat: showsChat) }
                    .buttonStyle(RowButton()).plainRow()
            }
        }
        if finder.isLooking {
            HStack(spacing: 10) {
                ProgressView()
                Text("Ищем в старых сообщениях…").font(.footnote).foregroundStyle(Color.dim)
            }
            .frame(maxWidth: .infinity, minHeight: 48).plainRow()
        } else if finder.hasMore {
            Button("Искать дальше") {
                next?.cancel()
                next = Task { do { try await finder.more(chats, model) } catch { model.alert = error.userText } }
            }
            .font(.subheadline.weight(.semibold)).foregroundStyle(Color.link).frame(maxWidth: .infinity, minHeight: 48).plainRow()
        }
    }
}

private struct HistoryRow: View {
    @Environment(AppModel.self) private var model
    let hit: HistorySearch.Hit
    let query: TextQuery
    let showsChat: Bool

    private var sender: String { hit.message.isOwn ? "Вы" : model.name(of: hit.message.sender) }
    private var title: String {
        guard showsChat, let chat = model.chats.first(where: { !Set($0.rooms).isDisjoint(with: hit.rooms) }) else { return sender }
        return chat.groupSize == nil && !hit.message.isOwn ? sender : "\(model.title(of: chat)) · \(sender)"
    }
    private var words: AttributedString {
        let text = query.excerpt(of: hit.message.searchable ?? "")
        var result = AttributedString(text)
        for range in query.ranges(in: text) {
            guard let place = Range(range, in: result) else { continue }
            result[place].font = .subheadline.weight(.semibold)
            result[place].foregroundColor = Color.link
        }
        return result
    }

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            Avatar(name: model.name(of: hit.message.sender), id: hit.message.sender, size: 42)
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Text(title).font(.callout.weight(.semibold)).foregroundStyle(Color.ink).lineLimit(1)
                    Spacer(minLength: 6)
                    Text(hit.message.date.brief).font(.footnote.monospacedDigit()).foregroundStyle(Color.dim)
                }
                Text(words).font(.subheadline).foregroundStyle(Color.dim).lineLimit(2).multilineTextAlignment(.leading)
            }
        }
        .padding(.vertical, 8)
        .accessibilityElement(children: .combine)
        .accessibilityHint("Показать в чате")
    }
}
