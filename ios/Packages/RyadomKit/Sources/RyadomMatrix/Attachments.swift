import Foundation
import MatrixRustSDK
import RyadomCore

/// Фото, видео или файл в сообщении. Файл и миниатюра зашифрованы на телефоне отправителя,
/// ключ лежит внутри зашифрованного сообщения, поэтому сервер хранит только шифротекст.
public struct Attachment: Equatable, Hashable, Sendable {
    public enum Kind: String, Sendable { case photo, video, voice, audio, file }

    public let kind: Kind
    public let name: String
    public let mimeType: String
    public let size: Int64?
    public let width, height: Int?
    public let duration: TimeInterval?
    public let caption: String?
    /// Громкость голосового по порядку, от 0 до 1. Прислал другой человек, поэтому длина и значения ограничены.
    public let waveform: [Float]
    /// Адрес вместе с ключом расшифровки. Не показывать и не писать в журналы.
    let source: String
    let thumbnail: String?

    /// Имя для временных файлов и кеша.
    public let id: String

    init(_ kind: Kind, name: String, mime: String?, size: UInt64?, width: UInt64? = nil, height: UInt64? = nil, duration: TimeInterval? = nil,
         caption: String?, waveform: [UInt16] = [], source: MediaSource, thumbnail: MediaSource?) {
        self.kind = kind
        self.name = name
        mimeType = mime ?? "application/octet-stream"
        self.size = size.map { Int64(clamping: $0) }
        self.width = width.map { Int(clamping: $0) }
        self.height = height.map { Int(clamping: $0) }
        self.duration = duration
        self.waveform = waveform.prefix(Outgoing.waveformLimit).map { min(Float($0) / 1024, 1) }
        self.caption = caption?.isEmpty == false ? caption : nil
        self.source = source.toJson()
        self.thumbnail = thumbnail?.toJson()
        id = String(source.url().map { $0.isLetter || $0.isNumber ? $0 : "_" })
    }

    public init?(_ type: MessageType) {
        switch type {
        case let .image(c):
            self.init(.photo, name: c.filename, mime: c.info?.mimetype ?? "image/jpeg", size: c.info?.size, width: c.info?.width, height: c.info?.height,
                      caption: c.caption, source: c.source, thumbnail: c.info?.thumbnailSource)
        case let .video(c):
            self.init(.video, name: c.filename, mime: c.info?.mimetype ?? "video/mp4", size: c.info?.size, width: c.info?.width, height: c.info?.height,
                      duration: c.info?.duration, caption: c.caption, source: c.source, thumbnail: c.info?.thumbnailSource)
        case let .audio(c):
            self.init(c.voice != nil ? .voice : .audio, name: c.filename, mime: c.info?.mimetype, size: c.info?.size, duration: c.audio?.duration ?? c.info?.duration,
                      caption: c.caption, waveform: c.audio?.waveform ?? [], source: c.source, thumbnail: nil)
        case let .file(c):
            self.init(.file, name: c.filename, mime: c.info?.mimetype, size: c.info?.size, caption: c.caption, source: c.source, thumbnail: c.info?.thumbnailSource)
        default: return nil
        }
    }

    /// Заполнено, если это стикер. Набора может ещё не быть в этой версии приложения, тогда показываем присланную картинку.
    public var sticker: StickerID? { kind == .photo ? StickerID(fileName: name) : nil }

    /// Имя без частей пути: его прислал другой человек.
    public var safeName: String {
        let clean = name.components(separatedBy: CharacterSet(charactersIn: "/\\:").union(.controlCharacters)).joined(separator: "_")
        let trimmed = String(clean.drop { $0 == "." }.suffix(120))
        return trimmed.isEmpty ? "файл" : trimmed
    }
}

/// Готовый к отправке файл: уже сжатый и без сведений о месте съёмки.
public struct Outgoing: Sendable {
    public struct Thumbnail: Sendable {
        public let jpeg: Data
        public let width, height: Int
        public init(jpeg: Data, width: Int, height: Int) {
            self.jpeg = jpeg
            self.width = width
            self.height = height
        }
    }

    public let kind: Attachment.Kind
    public let file: URL
    public let mimeType: String
    public let width, height: Int?
    public let duration: TimeInterval?
    public let thumbnail: Thumbnail?
    public let waveform: [Float]

    public init(kind: Attachment.Kind, file: URL, mimeType: String, width: Int? = nil, height: Int? = nil, duration: TimeInterval? = nil, thumbnail: Thumbnail? = nil, waveform: [Float] = []) {
        self.kind = kind
        self.file = file
        self.mimeType = mimeType
        self.width = width
        self.height = height
        self.duration = duration
        self.thumbnail = thumbnail
        self.waveform = waveform
    }

    /// Голосовое: AAC в m4a. Такой файл без помощи других библиотек играют и iPhone, и Android.
    public static func voice(_ file: URL, duration: TimeInterval, levels: [Float]) -> Outgoing {
        Outgoing(kind: .voice, file: file, mimeType: "audio/mp4", duration: duration, waveform: squeeze(levels, to: waveformLimit))
    }

    /// Стикер уходит обычной картинкой, поэтому его видят и старые версии. Имя файла говорит, какую анимацию играть.
    public static func sticker(_ file: URL) -> Outgoing { Outgoing(kind: .photo, file: file, mimeType: "image/webp", width: 512, height: 512) }

    public static let waveformLimit = 100

    /// Сжимает волну до нужного числа столбиков. Берётся самый громкий миг, иначе короткие слова пропали бы.
    public static func squeeze(_ levels: [Float], to count: Int) -> [Float] {
        guard levels.count > count, count > 0 else { return levels }
        return (0 ..< count).map { i in levels[i * levels.count / count ..< (i + 1) * levels.count / count].max() ?? 0 }
    }

    public static let limit: Int64 = 200 << 20
    public var size: Int64 { ((try? file.resourceValues(forKeys: [.fileSizeKey]))?.fileSize).map(Int64.init) ?? 0 }
}

extension ChatTimeline {
    /// Возвращается, когда SDK забрал файл в очередь: после этого исходный файл можно удалить.
    public func send(_ item: Outgoing, caption: String? = nil, replyTo eventID: String? = nil) async throws {
        guard item.size > 0 else { throw MatrixError.emptyFile }
        guard item.size <= Outgoing.limit else { throw MatrixError.fileTooBig }
        try await requireEncryption()
        let params = UploadParameters(source: .file(filename: item.file.path), caption: caption?.isEmpty == false ? caption : nil, formattedCaption: nil,
                                      mentions: nil, inReplyTo: eventID, extraContentJson: nil)
        let size = UInt64(item.size), width = item.width.map(UInt64.init), height = item.height.map(UInt64.init)
        let info = item.thumbnail.map { ThumbnailInfo(height: UInt64($0.height), width: UInt64($0.width), mimetype: "image/jpeg", size: UInt64($0.jpeg.count)) }
        let picture = item.thumbnail.map { UploadSource.data(bytes: $0.jpeg, filename: "thumbnail.jpg") }
        let handle: SendAttachmentJoinHandle = switch item.kind {
        case .photo:
            try timeline.sendImage(params: params, thumbnailSource: picture, imageInfo: .init(
                height: height, width: width, mimetype: item.mimeType, size: size, thumbnailInfo: info, thumbnailSource: nil, blurhash: nil, isAnimated: nil))
        case .video:
            try timeline.sendVideo(params: params, thumbnailSource: picture, videoInfo: .init(
                duration: item.duration, height: height, width: width, mimetype: item.mimeType, size: size, thumbnailInfo: info, thumbnailSource: nil, blurhash: nil))
        case .voice:
            try timeline.sendAttachment(params: params, attachment: .voice(audioInfo: .init(duration: item.duration, size: size, mimetype: item.mimeType), waveform: item.waveform))
        case .audio, .file:
            try timeline.sendFile(params: params, fileInfo: .init(mimetype: item.mimeType, size: size, thumbnailInfo: nil, thumbnailSource: nil))
        }
        try await handle.join()
    }
}

extension MatrixSession {
    private final class Watcher: ProgressWatcher {
        let f: @Sendable (Double) -> Void
        init(_ f: @escaping @Sendable (Double) -> Void) { self.f = f }
        func transmissionProgress(progress: TransmissionProgress) {
            if progress.total > 0 { f(Double(progress.current) / Double(progress.total)) }
        }
    }

    /// Миниатюра, а если отправитель её не приложил, то само фото, когда оно небольшое. Сначала смотрим сохранённое на телефоне.
    public func preview(of item: Attachment, in folder: URL) async throws -> Data? {
        if item.thumbnail != nil {
            try await saveThumbnail(of: item, to: folder)
            return try Data(contentsOf: MediaKeeper.thumbnail(item, in: folder))
        }
        guard item.kind == .photo, item.size ?? .max < 12 << 20 else { return nil }
        return try Data(contentsOf: await download(item, to: folder))
    }

    func saveThumbnail(of item: Attachment, to folder: URL) async throws {
        guard let thumbnail = item.thumbnail else { return }
        let file = MediaKeeper.thumbnail(item, in: folder)
        if FileManager.default.fileExists(atPath: file.path) { return }
        let data = try await Self.noticingGone { try await client.getMediaContent(mediaSource: .fromJson(json: thumbnail), progressWatcher: nil) }
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try data.write(to: file, options: .atomic)
    }

    /// Скачивает и расшифровывает файл в папку приложения.
    /// - Parameter isUrgent: файла ждёт человек. Пока такие есть, новые фоновые загрузки не начинаются.
    public func download(_ item: Attachment, to folder: URL, fromCache: Bool = false, isUrgent: Bool = false, progress: @escaping @Sendable (Double) -> Void = { _ in }) async throws -> URL {
        try await downloads.run(item.id, isUrgent: isUrgent, progress: progress) { report in try await self.fetch(item, to: folder, fromCache: fromCache, progress: report) }
    }

    private func fetch(_ item: Attachment, to folder: URL, fromCache: Bool, progress: @escaping @Sendable (Double) -> Void) async throws -> URL {
        let own = folder.appendingPathComponent(item.id, isDirectory: true), result = own.appendingPathComponent(item.safeName)
        if FileManager.default.fileExists(atPath: result.path) { return result }
        try FileManager.default.createDirectory(at: own, withIntermediateDirectories: true)
        do {
            let handle = try await Self.noticingGone {
                try await client.getMediaFile(mediaSource: .fromJson(json: item.source), filename: nil, mimeType: item.mimeType, useCache: fromCache,
                                              tempDir: own.path, progressWatcher: Watcher(progress))
            }
            guard try handle.persist(path: result.path) else { throw MatrixError.notReady }
        } catch {
            // Тот же файл мог одновременно скачать кто-то ещё.
            if FileManager.default.fileExists(atPath: result.path) { return result }
            throw error
        }
        return result
    }

    private static func noticingGone<T>(_ work: () async throws -> T) async throws -> T {
        do { return try await work() } catch let ClientError.MatrixApi(kind: .notFound, _, _, _) { throw MatrixError.mediaGone }
    }
}
