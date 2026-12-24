import AVFoundation
import Network
import Observation
import PhotosUI
import RyadomCore
import RyadomMatrix
import SwiftUI
import UniformTypeIdentifiers

// Вложения: подготовка перед отправкой, миниатюры и расшифрованные файлы.

/// Миниатюры в памяти и расшифрованные вложения на диске. Сервер хранит их недолго, поэтому папка постоянная, а не кеш,
/// который iOS чистит сама. Она под защитой iOS, не попадает в резервную копию и стирается при выходе.
@MainActor @Observable
final class MediaStore {
    static let shared = MediaStore()
    /// Доля скачанного по вложениям, которые сейчас открываются.
    private(set) var downloads: [String: Double] = [:]
    /// На телефоне нет места, и новые вложения не сохраняются.
    private(set) var isFull = false
    @ObservationIgnored private let small = NSCache<NSString, UIImage>()
    @ObservationIgnored var session: (() async throws -> MatrixSession)?
    @ObservationIgnored let keeper: MediaKeeper
    @ObservationIgnored private let network = NWPathMonitor()

    private init() {
        small.totalCostLimit = 80 << 20
        Self.prepareFolder()
        let network = network, folder = Self.folder, stickers = StickerBox.shared.catalog
        network.start(queue: .global(qos: .utility))
        keeper = MediaKeeper(folder: folder, conditions: .init(
            isCheap: { let path = network.currentPath; return path.status == .satisfied && !path.isExpensive && !path.isConstrained },
            freeSpace: { try? URL.applicationSupportDirectory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage },
            hasSticker: { stickers?.sticker($0) != nil }))
    }

    private static let folder = URL.applicationSupportDirectory.appendingPathComponent("Attachments", isDirectory: true)

    private static func prepareFolder() {
        let files = FileManager.default, old = URL.cachesDirectory.appendingPathComponent("Attachments", isDirectory: true)
        try? files.createDirectory(at: URL.applicationSupportDirectory, withIntermediateDirectories: true)
        // Раньше вложения лежали в кеше.
        if !files.fileExists(atPath: folder.path), files.fileExists(atPath: old.path) { try? files.moveItem(at: old, to: folder) }
        try? files.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
        var own = folder, values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? own.setResourceValues(values)
    }

    /// Скачивает новое и сообщает серверу, что оно сохранено.
    func keep(_ chats: [ChatSummary], session: MatrixSession, gate: GateClient) {
        Task {
            await keeper.look(chats, session: session, gate: gate)
            isFull = await keeper.isFull
        }
    }

    func ready(_ item: Attachment) -> UIImage? { small.object(forKey: item.id as NSString) }

    func thumbnail(_ item: Attachment) async -> UIImage? {
        if let ready = ready(item) { return ready }
        #if DEBUG
        if Demo.isOn { return Demo.photo }
        #endif
        guard let session = try? await session?(), let data = try? await session.preview(of: item, in: Self.folder) else { return nil }
        guard let image = await Task.detached(operation: { UIImage.reduced(data, to: 1000) }).value else { return nil }
        small.setObject(image, forKey: item.id as NSString, cost: Int(image.size.width * image.size.height * 4))
        return image
    }

    /// Скачивает, если ещё не скачано. Повторное нажатие во время загрузки ничего не начинает.
    func file(_ item: Attachment) async throws -> URL? {
        guard downloads[item.id] == nil, let connect = session else { return nil }
        downloads[item.id] = 0
        defer { downloads[item.id] = nil }
        return try await connect().download(item, to: Self.folder, isUrgent: true) { part in
            Task { @MainActor [weak self] in if self?.downloads[item.id] != nil { self?.downloads[item.id] = part } }
        }
    }

    func wipe() {
        small.removeAllObjects()
        isFull = false
        Task {
            await keeper.wipe()
            Self.prepareFolder()
        }
        VoicePlayer.shared.stop()
        VoiceRecorder.wipe()
        MediaPrep.clean()
    }
}

// MARK: Подготовка

/// Уменьшает и чистит файлы до отправки: место и время съёмки собеседнику не уходят.
enum MediaPrep {
    enum Problem: LocalizedError {
        case unreadable, video, voice
        var errorDescription: String? {
            switch self {
            case .unreadable: "Не получилось прочитать файл."
            case .video: "Не получилось подготовить видео."
            case .voice: "Не получилось начать запись. Возможно, микрофон занят другим приложением."
            }
        }
    }

    private static let folder = FileManager.default.temporaryDirectory.appendingPathComponent("Outgoing", isDirectory: true)

    static func clean() { try? FileManager.default.removeItem(at: folder) }

    /// У каждого файла своя папка, чтобы одинаковые имена не мешали друг другу.
    static func place(_ name: String) throws -> URL {
        let own = folder.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: own, withIntermediateDirectories: true)
        return own.appendingPathComponent(name)
    }

    static func discard(_ item: Outgoing) { try? FileManager.default.removeItem(at: item.file.deletingLastPathComponent()) }

    private static var stamp: String { Date().formatted(.verbatim("\(year: .defaultDigits)-\(month: .twoDigits)-\(day: .twoDigits) \(hour: .twoDigits(clock: .twentyFourHour, hourCycle: .zeroBased))-\(minute: .twoDigits)-\(second: .twoDigits)", timeZone: .current, calendar: .current)) }

    private static func thumbnail(_ image: UIImage) -> Outgoing.Thumbnail? {
        let k = min(1, 800 / max(image.size.width, image.size.height))
        let size = CGSize(width: max(1, (image.size.width * k).rounded()), height: max(1, (image.size.height * k).rounded()))
        guard let small = image.preparingThumbnail(of: size), let jpeg = small.jpegData(compressionQuality: 0.7) else { return nil }
        return .init(jpeg: jpeg, width: Int(size.width), height: Int(size.height))
    }

    static func photo(_ data: Data) throws -> (Outgoing, UIImage) {
        guard let image = UIImage.reduced(data, to: 2560), let jpeg = image.jpegData(compressionQuality: 0.82) else { throw Problem.unreadable }
        let file = try place("Фото \(stamp).jpg")
        try jpeg.write(to: file)
        return (Outgoing(kind: .photo, file: file, mimeType: "image/jpeg", width: Int(image.size.width), height: Int(image.size.height), thumbnail: thumbnail(image)), image)
    }

    static func video(_ source: URL) async throws -> (Outgoing, UIImage?) {
        let asset = AVURLAsset(url: source)
        let file = try place("Видео \(stamp).mp4")
        do { try await VideoSqueeze.run(asset, to: file) } catch {
            // Необычный ролик отдаём системе: выйдет тяжелее, но уйдёт.
            try? FileManager.default.removeItem(at: file)
            guard let export = AVAssetExportSession(asset: asset, presetName: AVAssetExportPreset1280x720) else { throw Problem.video }
            export.outputURL = file
            export.outputFileType = .mp4
            export.shouldOptimizeForNetworkUse = true
            export.metadataItemFilter = .forSharing() // без места съёмки
            await export.export()
            guard export.status == .completed else { throw export.error ?? Problem.video }
        }
        let ready = AVURLAsset(url: file)
        let generator = AVAssetImageGenerator(asset: ready)
        generator.appliesPreferredTrackTransform = true
        generator.maximumSize = CGSize(width: 1280, height: 1280)
        let frame = try? await generator.image(at: .zero).image
        let image = frame.map { UIImage(cgImage: $0) }
        return (Outgoing(kind: .video, file: file, mimeType: "video/mp4", width: image.map { Int($0.size.width) }, height: image.map { Int($0.size.height) },
                         duration: try? await ready.load(.duration).seconds, thumbnail: image.flatMap(thumbnail)), image)
    }

    /// Файл уходит как есть: внутри документа приложение ничего не меняет.
    static func file(_ source: URL) throws -> Outgoing {
        let isScoped = source.startAccessingSecurityScopedResource()
        defer { if isScoped { source.stopAccessingSecurityScopedResource() } }
        let copy = try place(source.lastPathComponent)
        var problem: NSError?, failure: Error?
        // Координатор дожидается, пока файл скачается из iCloud.
        NSFileCoordinator().coordinate(readingItemAt: source, error: &problem) { url in
            do { try FileManager.default.copyItem(at: url, to: copy) } catch { failure = error }
        }
        if let error = problem ?? failure { throw error }
        let type = UTType(filenameExtension: source.pathExtension)?.preferredMIMEType
        return Outgoing(kind: .file, file: copy, mimeType: type ?? "application/octet-stream")
    }
}

/// Видео из медиатеки приходит файлом, а не целиком в память.
private struct PickedMovie: Transferable {
    let url: URL
    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(contentType: .movie) { SentTransferredFile($0.url) } importing: { received in
            let copy = try MediaPrep.place("source." + received.file.pathExtension)
            try FileManager.default.copyItem(at: received.file, to: copy)
            return PickedMovie(url: copy)
        }
    }
}

// MARK: Выбор и предпросмотр

/// Выбранное, но ещё не отправленное.
@MainActor @Observable
final class AttachDraft {
    struct Item: Identifiable {
        enum State { case preparing, ready(Outgoing), failed(String) }
        let id = UUID()
        var state = State.preparing
        var image: UIImage?
        var name = ""
        var isVideo = false
    }

    var items: [Item] = []
    var isShown = false

    var ready: [Outgoing] { items.compactMap { if case let .ready(out) = $0.state { out } else { nil } } }
    var isPreparing: Bool { items.contains { if case .preparing = $0.state { true } else { false } } }

    func add(_ picked: [PhotosPickerItem]) {
        for item in picked {
            let isVideo = item.supportedContentTypes.contains { $0.conforms(to: .movie) }
            prepare(isVideo: isVideo) {
                if isVideo {
                    guard let movie = try await item.loadTransferable(type: PickedMovie.self) else { throw MediaPrep.Problem.unreadable }
                    defer { try? FileManager.default.removeItem(at: movie.url.deletingLastPathComponent()) }
                    return try await MediaPrep.video(movie.url)
                }
                guard let data = try await item.loadTransferable(type: Data.self) else { throw MediaPrep.Problem.unreadable }
                let (out, image) = try MediaPrep.photo(data)
                return (out, image)
            }
        }
    }

    func add(photo data: Data) {
        prepare {
            let (out, image) = try MediaPrep.photo(data)
            return (out, image)
        }
    }

    func add(video url: URL) { prepare(isVideo: true) { try await MediaPrep.video(url) } }

    func add(files: [URL]) { for url in files { prepare(name: url.lastPathComponent) { (try MediaPrep.file(url), nil) } } }

    private func prepare(name: String = "", isVideo: Bool = false, _ work: @escaping @Sendable () async throws -> (Outgoing, UIImage?)) {
        let item = Item(name: name, isVideo: isVideo)
        items.append(item)
        isShown = true
        Task {
            let result = await Task.detached { () -> Result<(Outgoing, UIImage?), Error> in
                do { return .success(try await work()) } catch { return .failure(error) }
            }.value
            guard let index = items.firstIndex(where: { $0.id == item.id }) else { // убрали, пока готовилось
                if case let .success((out, _)) = result { MediaPrep.discard(out) }
                return
            }
            switch result {
            case let .success((out, image)):
                items[index].image = image
                items[index].state = out.size > Outgoing.limit ? .failed(MatrixError.fileTooBig.userText) : .ready(out)
            case let .failure(error): items[index].state = .failed(error.userText)
            }
        }
    }

    func remove(_ id: UUID) {
        guard let index = items.firstIndex(where: { $0.id == id }) else { return }
        if case let .ready(out) = items[index].state { MediaPrep.discard(out) }
        items.remove(at: index)
        if items.isEmpty { isShown = false }
    }

    /// Отдаёт готовое на отправку. Файлы удалит тот, кто их отправит.
    func take() -> [Outgoing] {
        defer { items = []; isShown = false }
        return ready
    }

    func cancel() {
        ready.forEach(MediaPrep.discard)
        items = []
        isShown = false
    }
}

/// Скрепка со всеми способами что-то приложить.
struct AttachButton: View {
    let draft: AttachDraft
    let contact: () -> Void
    @State private var picked: [PhotosPickerItem] = []
    @State private var showsPhotos = false
    @State private var showsFiles = false
    @State private var showsCamera = false
    @State private var isForbidden = false

    var body: some View {
        Menu {
            Button("Фото или видео", systemImage: "photo.on.rectangle") { showsPhotos = true }
            if UIImagePickerController.isSourceTypeAvailable(.camera) { Button("Снять", systemImage: "camera") {
                Task { if await AVCaptureDevice.requestAccess(for: .video) { showsCamera = true } else { isForbidden = true } }
            } }
            Button("Файл", systemImage: "doc") { showsFiles = true }
            Button("Контакт", systemImage: "person.crop.circle", action: contact)
        } label: {
            Image(systemName: "paperclip").font(.system(size: 20)).foregroundStyle(Color.dim).frame(width: 44, height: 44).contentShape(Rectangle())
        }
        .accessibilityLabel("Прикрепить")
        .alert("Камера запрещена", isPresented: $isForbidden) {
            Button("Открыть настройки") { Permissions.openSettings() }
            Button("Не сейчас", role: .cancel) {}
        } message: { Text("Включите её в настройках, чтобы снимать прямо в чате.") }
        .photosPicker(isPresented: $showsPhotos, selection: $picked, maxSelectionCount: 10, selectionBehavior: .ordered, matching: .any(of: [.images, .videos]))
        .onChange(of: picked) { _, new in
            guard !new.isEmpty else { return }
            draft.add(new)
            picked = []
        }
        .fileImporter(isPresented: $showsFiles, allowedContentTypes: [.item], allowsMultipleSelection: true) { result in
            if case let .success(urls) = result { draft.add(files: urls) }
        }
        .fullScreenCover(isPresented: $showsCamera) { CameraPicker(draft: draft).ignoresSafeArea() }
    }
}

/// Системная камера.
private struct CameraPicker: UIViewControllerRepresentable {
    @Environment(\.dismiss) private var dismiss
    let draft: AttachDraft

    func makeUIViewController(context: Context) -> UIImagePickerController {
        let picker = UIImagePickerController()
        picker.sourceType = .camera
        picker.mediaTypes = [UTType.image.identifier, UTType.movie.identifier]
        picker.videoQuality = .typeHigh
        picker.videoMaximumDuration = 600
        picker.delegate = context.coordinator
        return picker
    }
    func updateUIViewController(_: UIImagePickerController, context _: Context) {}
    func makeCoordinator() -> Coordinator { Coordinator(self) }

    final class Coordinator: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
        let parent: CameraPicker
        init(_ parent: CameraPicker) { self.parent = parent }

        func imagePickerController(_: UIImagePickerController, didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
            if let url = info[.mediaURL] as? URL { parent.draft.add(video: url) } else if let image = info[.originalImage] as? UIImage, let data = image.jpegData(compressionQuality: 0.95) {
                parent.draft.add(photo: data)
            }
            parent.dismiss()
        }
        func imagePickerControllerDidCancel(_: UIImagePickerController) { parent.dismiss() }
    }
}

/// Последний взгляд перед отправкой и подпись.
struct AttachSheet: View {
    let draft: AttachDraft
    let send: ([Outgoing], String) -> Void
    @State private var caption = ""

    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: draft.items.count == 1 ? 260 : 140), spacing: 10)], spacing: 10) {
                    ForEach(draft.items) { tile($0) }
                }
                .padding(16)
            }
            .background(Backdrop())
            .safeAreaInset(edge: .bottom) {
                HStack(alignment: .bottom, spacing: 4) {
                    TextField("Подпись", text: $caption, axis: .vertical).lineLimit(1 ... 4).font(.callout).foregroundStyle(Color.ink)
                        .padding(.leading, 14).padding(.vertical, 11).frame(minHeight: 44)
                    Button { send(draft.take(), caption.trimmingCharacters(in: .whitespacesAndNewlines)) } label: {
                        Group { if draft.isPreparing { ProgressView().tint(.white) } else { Image(systemName: "arrow.up").font(.system(size: 18, weight: .semibold)) } }
                            .foregroundStyle(.white).frame(width: 44, height: 44)
                            .background(Color.deep, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                    }
                    .buttonStyle(PressButton()).accessibilityLabel(draft.isPreparing ? "Готовим" : "Отправить")
                    .disabled(draft.isPreparing || draft.ready.isEmpty)
                }
                .padding(4)
                .glass(RoundedRectangle(cornerRadius: 20, style: .continuous))
                .padding(.horizontal, 10).padding(.bottom, 8)
            }
            .navigationTitle(draft.items.count == 1 ? "Отправить" : "Отправить: \(draft.items.count)").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { draft.cancel() } } }
        }
        .interactiveDismissDisabled()
    }

    private func tile(_ item: AttachDraft.Item) -> some View {
        ZStack {
            Color.field
            if let image = item.image {
                Image(uiImage: image).resizable().scaledToFit()
                if item.isVideo { Image(systemName: "play.fill").font(.title2).foregroundStyle(.white).frame(width: 52, height: 52).background(.black.opacity(0.5), in: Circle()) }
            } else {
                VStack(spacing: 8) {
                    switch item.state {
                    case .preparing: ProgressView()
                    case .ready: Image(systemName: "doc").font(.system(size: 30)).foregroundStyle(Color.link)
                    case let .failed(reason):
                        Image(systemName: "exclamationmark.triangle").font(.title2).foregroundStyle(Color.danger)
                        Text(reason).font(.footnote).foregroundStyle(Color.danger)
                    }
                    if !item.name.isEmpty { Text(item.name).font(.footnote).foregroundStyle(Color.ink).lineLimit(3).truncationMode(.middle) }
                    if item.isVideo, case .preparing = item.state { Text("Сжимаем видео…").font(.footnote).foregroundStyle(Color.dim) }
                }
                .multilineTextAlignment(.center).padding(10)
            }
        }
        .frame(height: draft.items.count == 1 ? 340 : 150)
        .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(alignment: .topTrailing) {
            Button { draft.remove(item.id) } label: {
                Image(systemName: "xmark").font(.footnote.weight(.bold)).foregroundStyle(.white).frame(width: 28, height: 28).background(.black.opacity(0.55), in: Circle())
                    .frame(width: 44, height: 44)
            }
            .buttonStyle(PressButton()).accessibilityLabel("Убрать")
        }
    }
}

// MARK: В сообщении

extension Attachment {
    /// Место на экране известно до загрузки, поэтому переписка не прыгает.
    var shownSize: CGSize {
        let ratio = min(max(CGFloat(max(width ?? 4, 1)) / CGFloat(max(height ?? 3, 1)), 0.6), 1.9)
        return ratio > 1 ? CGSize(width: 264, height: 264 / ratio) : CGSize(width: 300 * ratio, height: 300)
    }
}

/// Фото, видео или файл внутри пузыря.
struct AttachmentView: View {
    let item: Attachment
    /// Доля отправленного, пока сообщение уходит.
    let upload: Double?
    let isSending: Bool
    @State private var image: UIImage?

    private var store: MediaStore { .shared }
    private var progress: Double? { isSending ? upload ?? 0 : store.downloads[item.id] }

    var body: some View {
        switch item.kind {
        case .photo, .video: picture
        case .voice, .audio, .file: file
        }
    }

    private var picture: some View {
        ZStack {
            Color.wall
            if let image = image ?? store.ready(item) { Image(uiImage: image).resizable().scaledToFill() } else {
                Image(systemName: item.kind == .video ? "video" : "photo").font(.title).foregroundStyle(Color.dim)
            }
            if let progress { ProgressRing(part: progress).padding(6).frame(width: 48, height: 48).background(.black.opacity(0.5), in: Circle()) } else if item.kind == .video {
                Image(systemName: "play.fill").font(.title2).foregroundStyle(.white).frame(width: 52, height: 52).background(.black.opacity(0.5), in: Circle())
            }
        }
        .frame(width: item.shownSize.width, height: item.shownSize.height)
        .overlay(alignment: .topLeading) {
            if item.kind == .video, let duration = item.duration {
                Text(Duration.seconds(duration.rounded()).formatted(.time(pattern: .minuteSecond))).font(.caption.monospacedDigit()).foregroundStyle(.white)
                    .padding(.horizontal, 7).padding(.vertical, 2).background(.black.opacity(0.55), in: Capsule()).padding(8)
            }
        }
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        .task(id: item.id) { if image == nil { image = await store.thumbnail(item) } }
        .accessibilityLabel(item.kind == .video ? "Видео" : "Фотография")
    }

    private var file: some View {
        HStack(spacing: 11) {
            ZStack {
                RoundedRectangle(cornerRadius: 14, style: .continuous).fill(Color.deep)
                if let progress { ProgressRing(part: progress).padding(14) } else { Image(systemName: item.kind == .audio ? "waveform" : "doc").font(.system(size: 20)).foregroundStyle(.white) }
            }
            .frame(width: 44, height: 44)
            VStack(alignment: .leading, spacing: 1) {
                Text(item.name).font(.callout.weight(.medium)).foregroundStyle(Color.ink).lineLimit(2).truncationMode(.middle)
                // Справа остаётся место под время.
                Text((item.size ?? 0).formatted(.byteCount(style: .file).locale(.russian))).font(.footnote).foregroundStyle(Color.dim).padding(.trailing, 64)
            }
        }
        .padding(.vertical, 2)
        .accessibilityElement(children: .combine)
    }

}

struct ProgressRing: View {
    let part: Double
    var body: some View {
        Circle().stroke(.white.opacity(0.3), lineWidth: 3)
            .overlay { Circle().trim(from: 0, to: max(0.04, part)).stroke(.white, style: StrokeStyle(lineWidth: 3, lineCap: .round)).rotationEffect(.degrees(-90)) }
            .animation(.linear(duration: 0.2), value: part)
            .accessibilityLabel("Готово \(Int(part * 100)) процентов")
    }
}
