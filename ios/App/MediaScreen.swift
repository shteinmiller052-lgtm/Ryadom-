import QuickLook
import RyadomCore
import RyadomMatrix
import SwiftUI

/// Всё, что прислали в чат: фото и видео, файлы, голосовые.
struct MediaScreen: View {
    enum Part: String, CaseIterable, Identifiable {
        case pictures = "Фото и видео", files = "Файлы", voices = "Голосовые"
        var id: Self { self }
        func holds(_ item: Attachment) -> Bool {
            switch item.kind {
            case .photo, .video: self == .pictures && item.sticker == nil
            case .file, .audio: self == .files
            case .voice: self == .voices
            }
        }
    }

    @Environment(AppModel.self) private var model
    let rooms: [String]
    @State private var shelf = MediaShelf()
    @State private var part = Part.pictures
    @State private var preview: URL?

    /// Новые сверху, по месяцам.
    private var months: [(title: String, items: [ChatMessage])] {
        var result: [(title: String, items: [ChatMessage])] = []
        for message in shelf.messages.reversed() where message.attachment.map(part.holds) == true && message.eventID != nil {
            let title = message.date.formatted(.dateTime.month(.wide).year().locale(.russian)).capitalizedFirst
            if result.last?.title == title { result[result.count - 1].items.append(message) } else { result.append((title, [message])) }
        }
        return result
    }

    var body: some View {
        let months = months
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 0) {
                ForEach(months, id: \.title) { month in
                    SectionTitle(month.title).padding(.horizontal, 16).padding(.top, 16).padding(.bottom, 6)
                    if part == .pictures { grid(month.items) } else { ForEach(month.items) { row($0) } }
                }
                // Дошли до конца загруженного: берём следующую порцию.
                if !shelf.isWhole { ProgressView().frame(maxWidth: .infinity).padding(24).onAppear { shelf.more(part) }.id(shelf.round) }
            }
            .frame(maxWidth: 824).frame(maxWidth: .infinity)
        }
        .overlay { if months.isEmpty, shelf.isWhole { ContentUnavailableView(empty.title, systemImage: empty.icon) } }
        .safeAreaInset(edge: .top) {
            Picker("Раздел", selection: $part) { ForEach(Part.allCases) { Text($0.rawValue).tag($0) } }
                .pickerStyle(.segmented).padding(.horizontal, 16).padding(.vertical, 8).frame(maxWidth: 520)
        }
        .background(Backdrop())
        .navigationTitle("Фото, видео и файлы").navigationBarTitleDisplayMode(.inline)
        .task { await shelf.open(rooms, model) }
        .onChange(of: part) { shelf.more(part) }
        .quickLookPreview($preview)
    }

    private var empty: (title: String, icon: String) {
        switch part {
        case .pictures: ("Здесь появятся фото и видео из этого чата", "photo")
        case .files: ("Здесь появятся файлы из этого чата", "doc")
        case .voices: ("Здесь появятся голосовые из этого чата", "mic")
        }
    }

    private func grid(_ items: [ChatMessage]) -> some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 104, maximum: 200), spacing: 3)], spacing: 3) {
            ForEach(items) { message in
                if let item = message.attachment {
                    Button { open(item) } label: { MediaTile(item: item) }
                        .buttonStyle(.plain)
                        .contextMenu { jump(message) }
                }
            }
        }
        .padding(.horizontal, 3)
    }

    @ViewBuilder private func row(_ message: ChatMessage) -> some View {
        if let item = message.attachment {
            VStack(alignment: .leading, spacing: 4) {
                if item.kind == .voice { VoiceView(message: message, item: item) } else {
                    Button { open(item) } label: { AttachmentView(item: item, upload: nil, isSending: false).contentShape(Rectangle()) }.buttonStyle(.plain)
                }
                Text(model.name(of: message.sender) + ", " + message.date.formatted(.dateTime.day().month(.wide).hour().minute().locale(.russian)))
                    .font(.footnote).foregroundStyle(Color.dim)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 16).padding(.vertical, 8)
            .contentShape(Rectangle())
            .contextMenu { jump(message) }
        }
    }

    @ViewBuilder private func jump(_ message: ChatMessage) -> some View {
        if let id = message.eventID { Button("Показать в чате", systemImage: "bubble.left") { model.show(id, in: rooms) } }
    }

    private func open(_ item: Attachment) {
        Task { do { if let file = try await MediaStore.shared.file(item) { preview = file } } catch { model.alert = error.userText } }
    }
}

/// Квадратная миниатюра.
private struct MediaTile: View {
    let item: Attachment
    @State private var image: UIImage?

    var body: some View {
        Color.wall
            .aspectRatio(1, contentMode: .fit)
            .overlay { if let image = image ?? MediaStore.shared.ready(item) { Image(uiImage: image).resizable().scaledToFill() } else { Image(systemName: "photo").foregroundStyle(Color.dim) } }
            .overlay { if let part = MediaStore.shared.downloads[item.id] { ProgressRing(part: part).padding(6).frame(width: 44, height: 44).background(.black.opacity(0.5), in: Circle()) } }
            .overlay(alignment: .bottomTrailing) {
                if item.kind == .video {
                    Label(Duration.seconds((item.duration ?? 0).rounded()).formatted(.time(pattern: .minuteSecond)), systemImage: "play.fill").font(.caption2.monospacedDigit()).foregroundStyle(.white)
                        .padding(.horizontal, 6).padding(.vertical, 2).background(.black.opacity(0.55), in: Capsule()).padding(4)
                }
            }
            .clipped()
            .contentShape(Rectangle())
            .task(id: item.id) { if image == nil { image = await MediaStore.shared.thumbnail(item) } }
            .accessibilityLabel(item.kind == .video ? "Видео" : "Фотография")
    }
}

@MainActor @Observable
private final class MediaShelf {
    private(set) var messages: [ChatMessage] = []
    private(set) var isWhole = false
    /// Меняется после каждой порции, чтобы строка внизу попросила следующую, если она всё ещё видна.
    private(set) var round = 0
    private var list: Dialog?
    private var isLoading = false

    func open(_ rooms: [String], _ model: AppModel) async {
        #if DEBUG
        if Demo.isOn {
            messages = (Demo.messages(in: "!anna") + Demo.messages(in: "!group")).filter { $0.attachment != nil }.sorted { $0.date < $1.date }
            isWhole = true
            return
        }
        #endif
        guard list == nil else { return }
        do {
            let made = try await model.connect().0.media(rooms)
            list = made
            await made.observe { list in Task { @MainActor [weak self] in self?.messages = list } }
            more(.pictures)
        } catch { model.alert = error.userText }
    }

    /// Догружает историю, пока в разделе не прибавится. Без связи показываем то, что уже есть на телефоне.
    func more(_ part: MediaScreen.Part) {
        guard let list, !isLoading, !isWhole else { return }
        isLoading = true
        Task {
            @MainActor func count() -> Int { messages.count { $0.attachment.map(part.holds) == true } }
            let before = count()
            for _ in 0 ..< 25 where !isWhole && count() < before + 18 {
                guard let isStart = try? await list.loadOlder() else { try? await Task.sleep(for: .seconds(3)); break }
                try? await Task.sleep(for: .milliseconds(120)) // лента приходит следом за ответом
                isWhole = isStart
            }
            isLoading = false
            round += 1
        }
    }
}

private extension String { var capitalizedFirst: String { prefix(1).uppercased() + dropFirst() } }

/// Поиск и вложения чата: строки в действиях чата и в сведениях о группе.
struct ChatContentRows: View {
    let rooms: [String]
    var opened: () -> Void = {}
    var body: some View {
        NavigationLink { HistoryScreen(rooms: rooms).onAppear(perform: opened) } label: { InfoRow(icon: "magnifyingglass", title: "Поиск по сообщениям", detail: "Ищет на этом телефоне, сервер запроса не видит") }
        NavigationLink { MediaScreen(rooms: rooms).onAppear(perform: opened) } label: { InfoRow(icon: "photo.on.rectangle", title: "Фото, видео и файлы") }
    }
}
