import PhotosUI
import RyadomCore
import RyadomMatrix
import SwiftUI

/// Наборы стикеров из общего каталога. Список и картинки хранятся на телефоне, чтобы панель работала и без сети.
@MainActor @Observable
final class PackShelf {
    static let shared = PackShelf()
    private(set) var mine = SharedStore.read(MyPacks.self, "packs.json") ?? MyPacks()
    @ObservationIgnored private let images = NSCache<NSString, UIImage>()
    @ObservationIgnored private var loading: [StickerID: Task<Data?, Never>] = [:]
    @ObservationIgnored var gate: (() async throws -> GateClient)?
    private static let folder = SharedStore.root.appendingPathComponent("StickerPacks", isDirectory: true)

    private init() { images.countLimit = 200 }

    private func file(_ id: StickerID) -> URL { Self.folder.appendingPathComponent(id.fileName) }

    func refresh() async {
        guard let mine = try? await gate?().myPacks(), mine != self.mine else { return }
        self.mine = mine
        SharedStore.write(mine, "packs.json")
        // Картинки убранных наборов больше не нужны.
        let kept = Set((mine.added + mine.own).map(\.id))
        for name in (try? FileManager.default.contentsOfDirectory(atPath: Self.folder.path)) ?? [] where StickerID(fileName: name).map({ kept.contains($0.pack) }) != true {
            try? FileManager.default.removeItem(at: Self.folder.appendingPathComponent(name))
        }
    }

    /// Уже показанная картинка: сразу, без чтения с диска.
    func ready(_ id: StickerID) -> UIImage? { images.object(forKey: id.fileName as NSString) }

    func image(_ id: StickerID) async -> UIImage? {
        if let ready = ready(id) { return ready }
        #if DEBUG
        if Demo.isOn { return StickerBox.shared.still(Demo.sticker(for: id)) }
        #endif
        guard let data = await data(id), let image = UIImage(data: data) else { return nil }
        images.setObject(image, forKey: id.fileName as NSString)
        return image
    }

    /// Файл стикера байт в байт, с диска или с сервера.
    func data(_ id: StickerID) async -> Data? {
        guard id.isShared else { return nil }
        let file = file(id), isKept = (mine.added + mine.own).contains { $0.id == id.pack }
        if let data = try? Data(contentsOf: file), id.isImage(data) { return data }
        if let task = loading[id] { return await task.value }
        let connect = gate
        let task = Task { () -> Data? in
            guard let data = try? await connect?().stickerImage(id) else { return nil }
            if isKept {
                try? FileManager.default.createDirectory(at: Self.folder, withIntermediateDirectories: true)
                try? data.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            }
            return data
        }
        loading[id] = task
        defer { loading[id] = nil }
        return await task.value
    }

    func forget() {
        mine = MyPacks()
        images.removeAllObjects()
        try? FileManager.default.removeItem(at: SharedStore.root.appendingPathComponent("packs.json"))
        try? FileManager.default.removeItem(at: Self.folder)
    }

    #if DEBUG
    func showDemo() { mine = Demo.packs }
    #endif
}

struct SharedSticker: View {
    let id: StickerID
    @State private var image: UIImage?

    var body: some View {
        ZStack {
            if let image = image ?? PackShelf.shared.ready(id) { Image(uiImage: image).resizable().scaledToFit() } else { RoundedRectangle(cornerRadius: 16, style: .continuous).fill(Color.field) }
        }
        .task(id: id) { image = await PackShelf.shared.image(id) }
    }
}

private let grid = [GridItem(.adaptive(minimum: 84, maximum: 120), spacing: 8)]

// MARK: Каталог

struct CatalogSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(AppModel.self) private var model
    @State private var search = ""
    @State private var found: [SharedPack] = []
    @State private var next = ""
    @State private var isLoading = true
    @State private var problem: String?
    @State private var path: [Route] = []

    enum Route: Hashable { case pack(String), editor(String?) }

    var body: some View {
        NavigationStack(path: $path) {
            List {
                if search.isEmpty {
                    Button { path = [.editor(nil)] } label: { InfoRow(icon: "plus", title: "Создать набор", detail: "Из своих картинок, до 50 штук") }.buttonStyle(RowButton()).plainRow()
                    let own = PackShelf.shared.mine.own
                    if !own.isEmpty {
                        header("Ваши наборы")
                        ForEach(own) { row($0) }
                    }
                }
                if !found.isEmpty { header("Общий каталог") }
                ForEach(found) { row($0) }
                if !next.isEmpty { ProgressView().frame(maxWidth: .infinity, minHeight: 48).plainRow().onAppear { Task { await more() } } }
            }
            .listStyle(.plain).clearList().environment(\.defaultMinListRowHeight, 0)
            .overlay {
                if found.isEmpty, search.isEmpty ? PackShelf.shared.mine.own.isEmpty : true {
                    if isLoading { ProgressView() } else {
                        ContentUnavailableView(problem == nil ? (search.isEmpty ? "Наборов пока нет" : "Ничего не нашли") : "Каталог не загрузился",
                                               systemImage: problem == nil ? "square.grid.2x2" : "wifi.exclamationmark", description: problem.map { Text($0) })
                    }
                }
            }
            .searchField($search)
            .navigationTitle("Стикеры").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } } }
            .task(id: search) { await load() }
            .refreshable { await load() }
            .navigationDestination(for: Route.self) { route in
                switch route {
                case let .pack(id): PackScreen(id: id, edit: { path.append(.editor(id)) }) { Task { await load() } }
                case let .editor(id): PackEditor(id: id) { path = []; Task { await load() } }
                }
            }
        }
    }

    private func header(_ text: String) -> some View { SectionTitle(text).padding(.horizontal, 10).padding(.top, 14).padding(.bottom, 4).plainRow() }

    private func row(_ pack: SharedPack) -> some View {
        Button { path = [pack.published ? .pack(pack.id) : .editor(pack.id)] } label: {
            HStack(spacing: 12) {
                Group { if pack.cover.isEmpty { Image(systemName: "photo").foregroundStyle(Color.dim) } else { SharedSticker(id: .init(pack: pack.id, id: pack.cover)) } }.frame(width: 48, height: 48)
                VStack(alignment: .leading, spacing: 2) {
                    Text(pack.title).font(.callout.weight(.semibold)).foregroundStyle(Color.ink).lineLimit(1)
                    Text(detail(pack)).font(.subheadline).foregroundStyle(Color.dim).lineLimit(1)
                }
                Spacer(minLength: 6)
                if pack.isAdded { Image(systemName: "checkmark").font(.system(size: 15, weight: .semibold)).foregroundStyle(Color.link).accessibilityLabel("Добавлен") }
            }
            .padding(.vertical, 6)
        }
        .buttonStyle(RowButton()).plainRow()
    }

    private func detail(_ pack: SharedPack) -> String {
        let count = "Картинок: \(pack.count)"
        if !pack.published { return "Черновик, " + count.lowercased() }
        return pack.isMine ? count : [count, pack.author?.displayName].compactMap { $0 }.joined(separator: ", ")
    }

    private func load() async {
        #if DEBUG
        if Demo.isOn { found = Demo.packs.added; isLoading = false; return }
        #endif
        do {
            if !search.isEmpty { try await Task.sleep(for: .milliseconds(300)) }
            let gate = try await model.connect().1
            async let shelf: Void = PackShelf.shared.refresh()
            let page = try await gate.packs(query: search)
            await shelf
            found = page.packs.filter { !$0.isMine || !search.isEmpty }
            next = page.next
            problem = nil
        } catch {
            if Task.isCancelled { return }
            problem = error.userText
        }
        isLoading = false
    }

    private func more() async {
        let query = search, from = next
        guard !from.isEmpty, let page = try? await model.connect().1.packs(query: query, after: from), query == search, from == next else { return }
        let known = Set(found.map(\.id))
        found += page.packs.filter { !known.contains($0.id) && (!$0.isMine || !query.isEmpty) }
        next = page.next
    }
}

// MARK: Один набор

/// Набор целиком: открывается из каталога и нажатием на стикер в чате.
struct PackScreen: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let id: String
    var edit: (() -> Void)?
    var changed: () -> Void = {}
    @State private var pack: SharedPack?
    @State private var problem: String?
    @State private var isBusy = false
    @State private var isDeleting = false

    var body: some View {
        ScrollView {
            if let pack {
                VStack(alignment: .leading, spacing: 14) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(pack.title).font(.title2.bold()).foregroundStyle(Color.ink)
                        Text(["Картинок: \(pack.count)", pack.author.map { "автор: \($0.displayName)" }].compactMap { $0 }.joined(separator: ", ")).font(.subheadline).foregroundStyle(Color.dim)
                    }
                    LazyVGrid(columns: grid, spacing: 8) {
                        ForEach(pack.items, id: \.id) { SharedSticker(id: .init(pack: pack.id, id: $0.id)).aspectRatio(1, contentMode: .fit).accessibilityLabel("Стикер \($0.emoji)") }
                    }
                }
                .padding(16)
            }
        }
        .overlay { if pack == nil { if let problem { ContentUnavailableView(problem, systemImage: "square.grid.2x2") } else { ProgressView() } } }
        .safeAreaInset(edge: .bottom) {
            if let pack {
                Button(pack.isAdded ? "Убрать у себя" : "Добавить себе") { toggle(pack) }.buttonStyle(BigButton(quiet: pack.isAdded)).disabled(isBusy)
                    .padding(.horizontal, 20).padding(.vertical, 10).background(Color.canvas)
            }
        }
        .background(Backdrop())
        .navigationTitle("Набор").navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if let pack, pack.canDelete {
                ToolbarItem(placement: .primaryAction) {
                    Menu {
                        if pack.isMine, let edit { Button("Изменить", systemImage: "pencil", action: edit) }
                        Button(pack.isMine ? "Удалить набор" : "Убрать из каталога", systemImage: "trash", role: .destructive) { isDeleting = true }
                    } label: { Label("Действия", systemImage: "ellipsis") }
                }
            }
        }
        .confirmationDialog("Удалить набор у всех?", isPresented: $isDeleting, titleVisibility: .visible) {
            Button("Удалить", role: .destructive) { act { try await $0.deletePack(id); changed(); dismiss() } }
        } message: { Text("Отправленные стикеры останутся в чатах.") }
        .alert("Рядом", isPresented: Binding(get: { pack != nil && problem != nil }, set: { if !$0 { problem = nil } })) { Button("Понятно") {} } message: { Text(problem ?? "") }
        .task { await load() }
    }

    private func load() async {
        #if DEBUG
        if Demo.isOn { pack = Demo.packs.added.first; return }
        #endif
        do { pack = try await model.connect().1.pack(id) } catch let error as GateError where error.code == "not_found" { problem = "Набор убран из каталога" } catch { problem = error.userText }
    }

    private func toggle(_ pack: SharedPack) {
        act {
            if pack.isAdded { try await $0.removePack(pack.id) } else { try await $0.addPack(pack.id) }
            self.pack = try await $0.pack(pack.id)
            changed()
        }
    }

    private func act(_ work: @escaping (GateClient) async throws -> Void) {
        isBusy = true
        Task {
            do { try await work(try await model.connect().1); await PackShelf.shared.refresh() } catch { problem = error.userText }
            isBusy = false
        }
    }
}

/// Набор присланного стикера, поверх чата.
struct PackSheet: View {
    @Environment(\.dismiss) private var dismiss
    let id: String
    var body: some View {
        NavigationStack { PackScreen(id: id).toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } } } }
            .presentationDetents([.medium, .large])
    }
}

// MARK: Создание и правка

/// Правки сохраняются сразу, а черновик виден только автору. Прервалась загрузка: набор можно продолжить позже.
struct PackEditor: View {
    @Environment(AppModel.self) private var model
    @State var id: String?
    let done: () -> Void
    @State private var pack: SharedPack?
    @State private var title = ""
    @State private var picked: [PhotosPickerItem] = []
    @State private var isPicking = false
    /// Сколько картинок ещё готовится и загружается.
    @State private var waiting = 0
    @State private var isBusy = false
    @State private var isDeleting = false
    @State private var problem: String?

    private var name: String { title.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var isNamed: Bool { (1 ... 32).contains(name.unicodeScalars.count) }
    private var items: [SharedPack.Item] { pack?.items ?? [] }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                TextField("Название набора", text: $title).font(.body).textInputAutocapitalization(.sentences).padding(14).card()
                Text("Набор увидят все, кто есть в приложении. Картинки каталога хранятся на вашем сервере открыто.").font(.footnote).foregroundStyle(Color.dim)
                LazyVGrid(columns: grid, spacing: 8) {
                    ForEach(items, id: \.id) { item in
                        SharedSticker(id: .init(pack: pack?.id ?? "", id: item.id)).aspectRatio(1, contentMode: .fit)
                            .contentShape(.contextMenuPreview, RoundedRectangle(cornerRadius: 16, style: .continuous))
                            .contextMenu {
                                if item != items.first { Button("Поставить первой", systemImage: "arrow.up.to.line") { move(item.id, before: items.first?.id) } }
                                Button("Убрать", systemImage: "trash", role: .destructive) { remove(item.id) }
                            }
                            .draggable(item.id)
                            .dropDestination(for: String.self) { ids, _ in ids.first.map { move($0, before: item.id) }; return true }
                            .accessibilityLabel("Стикер")
                    }
                    if waiting > 0 { ProgressView().frame(maxWidth: .infinity).aspectRatio(1, contentMode: .fit).background(Color.field, in: RoundedRectangle(cornerRadius: 16, style: .continuous)).accessibilityLabel("Загружаем: \(waiting)") }
                    else if items.count < 50 {
                        Button { isPicking = true } label: {
                            Image(systemName: "plus").font(.system(size: 24)).foregroundStyle(Color.link).frame(maxWidth: .infinity, maxHeight: .infinity).aspectRatio(1, contentMode: .fit)
                                .background(Color.highlight, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                        }
                        .buttonStyle(PressButton()).disabled(!isNamed).opacity(isNamed ? 1 : 0.5).accessibilityLabel("Добавить картинки")
                    }
                }
                if !items.isEmpty { Text("Удерживайте картинку, чтобы переставить её или убрать. Первая станет обложкой.").font(.footnote).foregroundStyle(Color.dim) }
                else if !isNamed { Text("Сначала придумайте название, до 32 знаков.").font(.footnote).foregroundStyle(Color.dim) }
                if pack != nil { Button("Удалить набор", role: .destructive) { isDeleting = true }.font(.callout).foregroundStyle(Color.danger).frame(minHeight: 44) }
            }
            .padding(16)
        }
        .scrollDismissesKeyboard(.immediately)
        .safeAreaInset(edge: .bottom) {
            Button(pack?.published == true ? "Готово" : "Опубликовать", action: publish).buttonStyle(BigButton()).disabled(!isNamed || items.isEmpty || waiting > 0 || isBusy)
                .padding(.horizontal, 20).padding(.vertical, 10).background(Color.canvas)
        }
        .background(Backdrop())
        .navigationTitle(id == nil ? "Новый набор" : "Изменить набор").navigationBarTitleDisplayMode(.inline)
        .photosPicker(isPresented: $isPicking, selection: $picked, maxSelectionCount: max(1, 50 - items.count), selectionBehavior: .ordered, matching: .images)
        .onChange(of: picked) { _, now in if !now.isEmpty { picked = []; Task { await upload(now) } } }
        .confirmationDialog("Удалить набор у всех?", isPresented: $isDeleting, titleVisibility: .visible) {
            Button("Удалить", role: .destructive) { change { gate, id in try await gate.deletePack(id); done() } }
        } message: { Text("Отправленные стикеры останутся в чатах.") }
        .alert("Рядом", isPresented: Binding(get: { problem != nil }, set: { if !$0 { problem = nil } })) { Button("Понятно") {} } message: { Text(problem ?? "") }
        .interactiveDismissDisabled(waiting > 0)
        .task { await load() }
    }

    private func load() async {
        #if DEBUG
        if Demo.isOn { (pack, title) = (Demo.packs.own.first, "Дача"); return }
        #endif
        guard pack == nil, let id else { return }
        do {
            let found = try await model.connect().1.pack(id)
            (pack, title) = (found, found.title)
        } catch { problem = error.userText }
    }

    private func upload(_ picked: [PhotosPickerItem]) async {
        waiting = picked.count
        defer { waiting = 0 }
        do {
            let gate = try await model.connect().1
            let draft: SharedPack
            if let pack { draft = pack } else { draft = try await gate.createPack(name) }
            (pack, id) = (draft, draft.id)
            for item in picked {
                do {
                    guard let data = try await item.loadTransferable(type: Data.self) else { throw StickerMaker.Problem.unreadable }
                    let webp = try await Task.detached(priority: .userInitiated) { try StickerMaker.make(data) }.value
                    _ = try await gate.upload(webp, to: draft.id)
                    pack = try await gate.pack(draft.id)
                } catch let error as StickerMaker.Problem { problem = error.errorDescription } // остальные картинки это не задерживает
                waiting -= 1
            }
        } catch { problem = error.userText }
        await PackShelf.shared.refresh()
    }

    private func move(_ sticker: String, before other: String?) {
        guard sticker != other, var order = pack?.items.map(\.id), let from = order.firstIndex(of: sticker) else { return }
        order.remove(at: from)
        order.insert(sticker, at: other.flatMap(order.firstIndex(of:)) ?? 0)
        change { gate, id in pack = try await gate.edit(id, order: order) }
    }

    private func remove(_ sticker: String) {
        change { gate, id in
            try await gate.deleteSticker(.init(pack: id, id: sticker))
            pack = try await gate.pack(id)
        }
    }

    private func publish() {
        change { gate, id in
            _ = try await gate.edit(id, title: name, published: true)
            done()
        }
    }

    private func change(_ work: @escaping (GateClient, String) async throws -> Void) {
        guard let id = pack?.id, !isBusy else { return }
        isBusy = true
        Task {
            do { try await work(try await model.connect().1, id) } catch { problem = error.userText }
            await PackShelf.shared.refresh()
            isBusy = false
        }
    }
}
