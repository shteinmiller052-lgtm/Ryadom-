import ImageIO
import RyadomCore
import SwiftUI

// Гифки из общей базы KLIPY. Телефон берёт их прямо оттуда, своей копии не хранит: таковы правила базы.

@MainActor @Observable
final class GifShelf {
    static let shared = GifShelf()
    /// Популярное держим до закрытия приложения: число запросов в базу ограничено на всех сразу.
    private(set) var popular = Results()
    @ObservationIgnored private var base: GifBase?
    @ObservationIgnored var gate: (() async throws -> GateClient)?

    struct Results {
        var gifs: [Gif] = []
        var page = 0
        var hasNext = true

        mutating func add(_ next: GifBase.Page) {
            let known = Set(gifs.map(\.id))
            var fresh = Set<String>()
            gifs += next.gifs.filter { !known.contains($0.id) && fresh.insert($0.id).inserted }
            page += 1
            hasNext = next.hasNext && !next.gifs.isEmpty
        }
    }

    func more(_ results: Results, query: String) async throws -> Results {
        var results = results
        #if DEBUG
        if Demo.isOn { results.add(.init(gifs: query == "нет" ? [] : Demo.gifs, hasNext: false)); if query.isEmpty { popular = results }; return results }
        #endif
        if base == nil {
            do { base = try await gate?().gifBase() } catch let error as GateError {
                throw GifBase.Unavailable(error.code == "not_found" ? "на сервере нет ключа" : "сервер ответил ошибкой")
            } catch { throw GifBase.Unavailable("нет связи с сервером") }
        }
        guard let base else { throw GifBase.Unavailable("обновите приложение") }
        results.add(try await base.page(results.page + 1, query: query))
        if query.isEmpty { popular = results }
        return results
    }

    func forget() { base = nil; popular = Results() }
}

/// Скачивает сами картинки. Узел проверен в `GifLink`, а перенаправления запрещены, иначе они увели бы на чужой.
private final class GifFiles: NSObject, URLSessionTaskDelegate, Sendable {
    static let shared = GifFiles()
    private static let limit = 16 << 20
    private let session: URLSession

    override init() {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 20
        config.httpShouldSetCookies = false
        config.httpCookieAcceptPolicy = .never
        config.urlCache = URLCache(memoryCapacity: 48 << 20, diskCapacity: 0)
        session = URLSession(configuration: config)
    }

    func urlSession(_: URLSession, task _: URLSessionTask, willPerformHTTPRedirection _: HTTPURLResponse, newRequest _: URLRequest) async -> URLRequest? { nil }

    func data(_ url: URL) async throws -> Data {
        let (bytes, response) = try await session.bytes(for: URLRequest(url: url), delegate: self)
        guard (response as? HTTPURLResponse)?.statusCode == 200, response.expectedContentLength <= Self.limit else { throw URLError(.badServerResponse) }
        var data = Data()
        data.reserveCapacity(max(0, Int(response.expectedContentLength)))
        for try await byte in bytes {
            data.append(byte)
            if data.count > Self.limit { throw URLError(.dataLengthExceedsMaximum) }
        }
        return data
    }
}

/// Кадры разбираются по одному, пока гифка на экране: все сразу заняли бы десятки мегабайт.
private actor GifFrames {
    private let source: CGImageSource
    nonisolated let count: Int

    init?(_ data: Data) {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary) else { return nil }
        self.source = source
        count = CGImageSourceGetCount(source)
        if count == 0 { return nil }
    }

    func frame(_ index: Int, side: CGFloat) -> (image: UIImage, pause: Double)? {
        let options = [kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceShouldCacheImmediately: true, kCGImageSourceThumbnailMaxPixelSize: side] as [CFString: Any]
        guard let image = CGImageSourceCreateThumbnailAtIndex(source, index, options as CFDictionary) else { return nil }
        let all = CGImageSourceCopyPropertiesAtIndex(source, index, nil) as? [CFString: Any], webp = all?[kCGImagePropertyWebPDictionary] as? [CFString: Any]
        let pause = (webp?[kCGImagePropertyWebPUnclampedDelayTime] ?? webp?[kCGImagePropertyWebPDelayTime]) as? Double ?? 0.1
        return (UIImage(cgImage: image), pause < 0.02 ? 0.1 : pause)
    }
}

/// Движущаяся картинка. Крутится, пока видна на экране.
struct GifPicture: View {
    @Environment(\.accessibilityReduceMotion) private var still
    @Environment(\.displayScale) private var scale
    let link: GifLink
    /// Больше этого в точках картинка на экране не бывает.
    let side: CGFloat
    /// В сетке нажатие отправляет, поэтому запускать нажатием и повторять загрузку можно только в чате.
    var isActive = true
    @State private var image: UIImage?
    @State private var hasFailed = false
    @State private var turn = 0
    @State private var isAsked = false

    private struct Key: Equatable { let link: GifLink; let turn: Int; let isPlaying: Bool }
    private var isPlaying: Bool { isAsked || !still && !ProcessInfo.processInfo.isLowPowerModeEnabled }

    var body: some View {
        ZStack {
            Color.highlight
            if let image { Image(uiImage: image).resizable().scaledToFill() } else if hasFailed {
                VStack(spacing: 6) {
                    Image(systemName: "arrow.clockwise").font(.system(size: 20))
                    if isActive { Text("Гифка не загрузилась").font(.footnote).multilineTextAlignment(.center) }
                }
                .foregroundStyle(Color.dim).padding(8)
            } else { ProgressView() }
            if image != nil, !isPlaying, isActive {
                Image(systemName: "play.fill").font(.system(size: 18)).foregroundStyle(.white).frame(width: 44, height: 44).background(.black.opacity(0.45), in: Circle())
            }
        }
        .contentShape(Rectangle())
        .modifier(TapIf(isOn: isActive && (hasFailed || image != nil && (still || isAsked || !isPlaying))) {
            if hasFailed { hasFailed = false; turn += 1 } else { isAsked.toggle() }
        })
        .task(id: Key(link: link, turn: turn, isPlaying: isPlaying)) { await play() }
    }

    private func play() async {
        guard let data = await load(), let frames = GifFrames(data) else {
            if !Task.isCancelled { hasFailed = true }
            return
        }
        hasFailed = false
        var index = 0
        while !Task.isCancelled {
            let start = ContinuousClock.now
            guard let next = await frames.frame(index, side: side * scale) else {
                if image == nil { hasFailed = true }
                return
            }
            image = next.image
            guard isPlaying, frames.count > 1 else { return }
            index = (index + 1) % frames.count
            try? await Task.sleep(until: start + .seconds(next.pause), clock: .continuous)
        }
    }

    private func load() async -> Data? {
        #if DEBUG
        if Demo.isOn { return link.url.lastPathComponent == "none.webp" ? nil : Demo.gifData }
        #endif
        return try? await GifFiles.shared.data(link.url)
    }
}

/// Лишний распознаватель нажатий мешал бы кнопке, внутри которой лежит картинка.
private struct TapIf: ViewModifier {
    let isOn: Bool
    let run: () -> Void
    func body(content: Content) -> some View { if isOn { content.onTapGesture(perform: run) } else { content } }
}

/// Гифка в переписке. Место занимает сразу по размерам из сообщения.
struct GifMessage: View {
    let link: GifLink

    private var size: CGSize {
        let width = CGFloat(link.width), height = CGFloat(link.height), scale = min(248 / width, 280 / height)
        return CGSize(width: max(width * scale, 96), height: max(height * scale, 72))
    }

    var body: some View {
        GifPicture(link: link, side: max(size.width, size.height))
            .frame(width: size.width, height: size.height)
            .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
            .accessibilityElement(children: .ignore).accessibilityLabel("Гифка")
    }
}

/// Вкладка «GIF» в панели стикеров.
struct GifTab: View {
    let send: (GifLink) -> Void
    @State private var text = ""
    /// Запрос, к которому относится выдача.
    @State private var query = ""
    @State private var results = GifShelf.shared.popular
    @State private var failure: String?
    @State private var isLoading = false
    @State private var turn = 0
    @FocusState private var isTyping: Bool

    private struct Key: Equatable { let query: String; let turn: Int }
    /// Одна буква ничего не ищет.
    private var wanted: String {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return clean.count < 2 ? "" : String(clean.prefix(80))
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                Image(systemName: "magnifyingglass").font(.system(size: 16, weight: .medium)).foregroundStyle(Color.dim).accessibilityHidden(true)
                // Эти слова требуют правила базы.
                TextField("Search KLIPY", text: $text).font(.callout).foregroundStyle(Color.ink).focused($isTyping).submitLabel(.search).autocorrectionDisabled()
                    .accessibilityAddTraits(.isSearchField)
                if !text.isEmpty {
                    Button { text = "" } label: { Image(systemName: "xmark.circle.fill").foregroundStyle(Color.dim).frame(width: 40, height: 40).contentShape(Rectangle()) }
                        .buttonStyle(.plain).accessibilityLabel("Очистить")
                }
            }
            .padding(.leading, 14).padding(.trailing, text.isEmpty ? 14 : 0)
            .frame(minHeight: 40).background(Color.field, in: Capsule())
            .padding(.horizontal, 12).padding(.vertical, 6)
            ScrollView {
                if let failure, results.gifs.isEmpty {
                    VStack(spacing: 6) {
                        Text("База гифок сейчас недоступна").font(.callout).foregroundStyle(Color.ink)
                        Text(failure).font(.footnote).foregroundStyle(Color.dim).multilineTextAlignment(.center)
                        Button("Повторить") { turn += 1 }.font(.callout.weight(.semibold)).foregroundStyle(Color.link).frame(minHeight: 44)
                    }
                    .frame(maxWidth: .infinity).padding(.top, 24)
                } else if results.gifs.isEmpty, isLoading || results.hasNext {
                    ProgressView().frame(maxWidth: .infinity).padding(.top, 40)
                } else if results.gifs.isEmpty {
                    Text("Ничего не нашлось").font(.callout).foregroundStyle(Color.dim).frame(maxWidth: .infinity).padding(.top, 40)
                } else { grid }
            }
            .scrollDismissesKeyboard(.immediately)
            Text("Powered by KLIPY").font(.caption2).foregroundStyle(Color.dim).padding(.vertical, 3)
        }
        .task(id: Key(query: wanted, turn: turn)) { await look() }
    }

    private var grid: some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 150), spacing: 4)], spacing: 4) {
            ForEach(results.gifs) { gif in
                Button { send(gif.large) } label: {
                    Color.clear.aspectRatio(1.4, contentMode: .fit)
                        .overlay { GifPicture(link: gif.small, side: 220, isActive: false).allowsHitTesting(false) }
                        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous)).contentShape(Rectangle())
                }
                .buttonStyle(PressButton())
                .accessibilityLabel(gif.title.isEmpty ? "Гифка" : "Гифка: \(gif.title)")
                .onAppear { if gif.id == results.gifs.last?.id { Task { await more() } } }
            }
        }
        .padding(.horizontal, 8).padding(.bottom, 8)
    }

    private func look() async {
        let now = wanted
        guard now != query || results.page == 0 || failure != nil else { return }
        if now.isEmpty, GifShelf.shared.popular.page > 0 { (query, results, failure) = (now, GifShelf.shared.popular, nil); return }
        // Ждём паузу в наборе: число запросов ограничено.
        if !now.isEmpty { try? await Task.sleep(for: .milliseconds(500)) }
        guard !Task.isCancelled else { return }
        (query, results, failure) = (now, .init(), nil)
        await more()
    }

    private func more() async {
        let asked = query
        guard !isLoading || results.page == 0, results.hasNext else { return }
        isLoading = true
        do {
            let next = try await GifShelf.shared.more(results, query: asked)
            if asked == query { (results, failure) = (next, nil) }
        } catch { if asked == query, !Task.isCancelled { failure = (error as? GifBase.Unavailable)?.reason ?? "нет связи" } }
        if asked == query { isLoading = false }
    }
}
