import CoreText
import Lottie
import Observation
import RyadomCore
import RyadomMatrix
import SwiftUI

// Стикеры и живые эмодзи. Набор лежит внутри приложения, с сервера ничего не загружается.

@MainActor @Observable
final class StickerBox {
    static let shared = StickerBox()
    let catalog = StickerCatalog.shared
    private(set) var recentStickers: [StickerID]
    private(set) var recentEmoji: [String]
    @ObservationIgnored private let emojiFiles: [String: String]
    @ObservationIgnored private let stills = NSCache<NSURL, UIImage>()
    @ObservationIgnored private let animations = NSCache<NSURL, LottieAnimation>()
    /// Кадр покоя: у части эмодзи первый кадр пустой или не похож на символ. Доля длины от 0 до 1.
    @ObservationIgnored private let rests: [String: Double]
    @ObservationIgnored private var drawable: [String: Bool] = [:]

    private init() {
        emojiFiles = Dictionary((catalog?.emoji ?? []).flatMap(\.items).map { (BigEmoji.key($0.e), $0.file) }, uniquingKeysWith: { a, _ in a })
        rests = Self.readRests()
        recentStickers = (UserDefaults.standard.stringArray(forKey: "recent-stickers") ?? []).compactMap { StickerID(fileName: $0) }
        recentEmoji = UserDefaults.standard.stringArray(forKey: "recent-emoji") ?? []
        animations.countLimit = 60
        stills.countLimit = 60
    }

    private static func readRests() -> [String: Double] {
        guard let data = try? Data(contentsOf: StickerCatalog.folder.appendingPathComponent("kadry.json")),
              let percents = try? JSONDecoder().decode([String: Double].self, from: data) else { return [:] }
        return percents.mapValues { min(max($0 / 100, 0), 1) }
    }

    func rest(of url: URL) -> Double { rests[url.deletingPathExtension().lastPathComponent] ?? 0 }

    private func file(_ id: StickerID, _ type: String) -> URL? {
        guard catalog?.sticker(id) != nil else { return nil } // имя мог прислать другой человек
        return StickerCatalog.folder.appendingPathComponent("packs/\(id.pack)/\(id.id).\(type)")
    }

    func animation(of id: StickerID) -> URL? { file(id, "json") }
    func animation(of emoji: String) -> URL? { emojiFiles[BigEmoji.key(emoji)].map { StickerCatalog.folder.appendingPathComponent("emoji/\($0).json") } }

    func still(_ id: StickerID) -> UIImage? {
        if id.isShared { return PackShelf.shared.ready(id) }
        guard let url = file(id, "webp") else { return nil }
        if let ready = stills.object(forKey: url as NSURL) { return ready }
        guard let image = UIImage(contentsOfFile: url.path) else { return nil }
        stills.setObject(image, forKey: url as NSURL)
        return image
    }

    func load(_ url: URL) async -> LottieAnimation? {
        if let ready = animations.object(forKey: url as NSURL) { return ready }
        let made = await Task.detached(priority: .userInitiated) { LottieAnimation.filepath(url.path, animationCache: nil) }.value
        if let made { animations.setObject(made, forKey: url as NSURL) }
        return made
    }

    /// Есть ли символ в шрифте этого iPhone. Самые новые эмодзи прежние версии iOS показали бы пустым квадратом.
    func canDraw(_ emoji: String) -> Bool {
        if let known = drawable[emoji] { return known }
        let line = CTLineCreateWithAttributedString(NSAttributedString(string: emoji, attributes: [.font: UIFont(name: "AppleColorEmoji", size: 20) ?? .systemFont(ofSize: 20)]))
        let result = (CTLineGetGlyphRuns(line) as? [CTRun] ?? []).allSatisfy { run in
            var glyphs = [CGGlyph](repeating: 0, count: CTRunGetGlyphCount(run))
            CTRunGetGlyphs(run, CFRange(), &glyphs)
            let font = (CTRunGetAttributes(run) as NSDictionary)[kCTFontAttributeName as String]
            let name = font.map { CTFontCopyPostScriptName($0 as! CTFont) as String } ?? ""
            return !glyphs.contains(0) && !name.contains("LastResort")
        }
        drawable[emoji] = result
        return result
    }

    func outgoing(_ id: StickerID) async throws -> Outgoing {
        if id.isShared {
            guard let data = await PackShelf.shared.data(id) else { throw URLError(.notConnectedToInternet) }
            let copy = try MediaPrep.place(id.fileName)
            try data.write(to: copy)
            return .sticker(copy)
        }
        guard let source = file(id, "webp") else { throw MediaPrep.Problem.unreadable }
        let copy = try MediaPrep.place(id.fileName)
        try FileManager.default.copyItem(at: source, to: copy)
        return .sticker(copy)
    }

    func used(_ id: StickerID) {
        recentStickers = Array(([id] + recentStickers.filter { $0 != id }).prefix(16))
        UserDefaults.standard.set(recentStickers.map(\.fileName), forKey: "recent-stickers")
    }

    func used(_ emoji: String) {
        recentEmoji = Array(([emoji] + recentEmoji.filter { $0 != emoji }).prefix(32))
        UserDefaults.standard.set(recentEmoji, forKey: "recent-emoji")
    }

    func forget() {
        recentStickers = []
        recentEmoji = []
        for key in ["recent-stickers", "recent-emoji"] { UserDefaults.standard.removeObject(forKey: key) }
    }
}

/// Анимация из файла: играет заданное число раз и останавливается на кадре покоя.
private struct Player: UIViewRepresentable {
    let animation: LottieAnimation
    /// `nil` значит по кругу, 0 оставляет кадр покоя.
    let loops: Int?
    /// Новое значение запускает заново.
    let turn: Int
    let rest: Double

    final class Coordinator { var turn = -1 }
    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context _: Context) -> LottieAnimationView {
        let view = LottieAnimationView(animation: animation, configuration: LottieConfiguration(renderingEngine: .automatic))
        view.contentMode = .scaleAspectFit
        view.backgroundBehavior = .pauseAndRestore
        view.isUserInteractionEnabled = false
        for axis in [NSLayoutConstraint.Axis.horizontal, .vertical] { view.setContentCompressionResistancePriority(.defaultLow, for: axis) }
        return view
    }

    func updateUIView(_ view: LottieAnimationView, context: Context) {
        guard context.coordinator.turn != turn else { return }
        context.coordinator.turn = turn
        guard loops != 0 else { view.currentProgress = rest; return }
        view.loopMode = loops.map { $0 == 1 ? .playOnce : .repeat(Float($0)) } ?? .loop
        view.stop()
        view.play { [weak view, rest] isDone in if isDone { view?.currentProgress = rest } }
    }

    static func dismantleUIView(_ view: LottieAnimationView, coordinator _: Coordinator) { view.stop() }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView _: LottieAnimationView, context _: Context) -> CGSize? { proposal.replacingUnspecifiedDimensions() }
}

/// Живая картинка с неподвижной заменой, пока файл читается, и для тех, кто выключил движение.
struct LiveArt<Still: View>: View {
    @Environment(\.accessibilityReduceMotion) private var still
    let file: URL?
    let loops: Int?
    var turn = 0
    /// Замены нет, и даже без движения нужен первый кадр анимации.
    var needsFrame = false
    @ViewBuilder let instead: () -> Still
    @State private var animation: LottieAnimation?

    private var isQuiet: Bool { still || ProcessInfo.processInfo.isLowPowerModeEnabled }

    var body: some View {
        ZStack {
            if let animation, let file, !isQuiet || needsFrame { Player(animation: animation, loops: isQuiet ? 0 : loops, turn: turn, rest: StickerBox.shared.rest(of: file)) } else { instead() }
        }
        .task(id: file) {
            guard let file, !isQuiet || needsFrame else { return }
            animation = await StickerBox.shared.load(file)
        }
    }
}

/// Стикер в переписке. Незнакомый приходит картинкой от отправителя.
struct StickerMessage: View {
    let id: StickerID
    let item: Attachment
    @State private var turn = 0
    @State private var image: UIImage?
    @State private var showsPack = false

    var body: some View {
        let box = StickerBox.shared, sticker = box.catalog?.sticker(id)
        // Чужой набор показываем присланной картинкой: имя файла мог написать кто угодно.
        let own = id.isShared ? nil : box.still(id)
        LiveArt(file: box.animation(of: id), loops: 3, turn: turn) {
            if let picture = own ?? image ?? MediaStore.shared.ready(item) { Image(uiImage: picture).resizable().scaledToFit() } else { Color.clear }
        }
        .frame(width: 176, height: 176)
        .contentShape(Rectangle())
        .onTapGesture { if id.isShared { showsPack = true } else { turn += 1 } }
        .task {
            guard sticker == nil else { return }
            image = await MediaStore.shared.thumbnail(item)
            // С сервера вложение уже стёрто, но в каталоге картинка могла остаться.
            if image == nil, id.isShared { image = await PackShelf.shared.image(id) }
        }
        .sheet(isPresented: $showsPack) { PackSheet(id: id.pack) }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(sticker.map { "Стикер: \($0.text)" } ?? "Стикер")
    }
}

/// Сообщение из одного, двух или трёх эмодзи.
struct BigEmojiMessage: View {
    let emoji: [String]
    @State private var turn = 0

    private var size: CGFloat { emoji.count == 1 ? 112 : 78 }

    var body: some View {
        HStack(spacing: 4) {
            ForEach(Array(emoji.enumerated()), id: \.offset) { _, sign in EmojiArt(emoji: sign, size: size, loops: 1, turn: turn) }
        }
        .contentShape(Rectangle())
        .onTapGesture { turn += 1 }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(emoji.joined(separator: " "))
    }
}

struct EmojiArt: View {
    let emoji: String
    let size: CGFloat
    var loops: Int?
    var turn = 0

    var body: some View {
        let box = StickerBox.shared
        LiveArt(file: box.animation(of: emoji), loops: loops, turn: turn, needsFrame: !box.canDraw(emoji)) {
            Text(emoji).font(.system(size: size * 0.8)).minimumScaleFactor(0.5).lineLimit(1)
        }
        .frame(width: size, height: size)
    }
}

// MARK: Панель

/// Панель вместо клавиатуры: недавние, эмодзи и наборы стикеров.
struct StickerPanel: View {
    private enum Tab: Hashable { case recent, emoji, gif, pack(String), shared(String) }

    @Environment(AppModel.self) private var model

    let type: (String) -> Void
    let erase: () -> Void
    let send: (StickerID) -> Void
    let sendGif: (GifLink) -> Void
    @State private var tab: Tab
    @State private var showsCatalog = false

    init(type: @escaping (String) -> Void, erase: @escaping () -> Void, send: @escaping (StickerID) -> Void, sendGif: @escaping (GifLink) -> Void) {
        self.type = type
        self.erase = erase
        self.send = send
        self.sendGif = sendGif
        let box = StickerBox.shared
        #if DEBUG
        if Demo.isOn, Demo.screen == "panelemoji" { _tab = State(initialValue: .emoji); return }
        if Demo.isOn, Demo.screen == "panelgif" { _tab = State(initialValue: .gif); return }
        if Demo.isOn, Demo.screen == "panelovoshi" { _tab = State(initialValue: .pack("ovoshi")); return }
        #endif
        _tab = State(initialValue: box.recentStickers.isEmpty ? box.catalog?.packs.first.map { .pack($0.id) } ?? .emoji : .recent)
    }

    private var box: StickerBox { .shared }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 4) {
                ScrollView(.horizontal, showsIndicators: false) { HStack(spacing: 4) {
                if !box.recentStickers.isEmpty || !box.recentEmoji.isEmpty { button(.recent, "Недавние") { Image(systemName: "clock").font(.system(size: 19)) } }
                button(.emoji, "Эмодзи") { Image(systemName: "face.smiling").font(.system(size: 20)) }
                if model.me?.canGifs == true { button(.gif, "Гифки") { Text("GIF").font(.system(size: 13, weight: .bold, design: .rounded)).padding(.horizontal, 5).padding(.vertical, 3).overlay { RoundedRectangle(cornerRadius: 6, style: .continuous).stroke(lineWidth: 1.6) } } }
                ForEach(box.catalog?.packs ?? []) { pack in
                    button(.pack(pack.id), "Стикеры: \(pack.title)") {
                        if let cover = box.still(.init(pack: pack.id, id: pack.cover)) { Image(uiImage: cover).resizable().scaledToFit().padding(4) }
                    }
                }
                ForEach(PackShelf.shared.mine.added) { pack in
                    button(.shared(pack.id), "Стикеры: \(pack.title)") { SharedSticker(id: .init(pack: pack.id, id: pack.cover)).padding(4) }
                }
                if model.me?.canStickers == true {
                    Button { showsCatalog = true } label: { Image(systemName: "plus").font(.system(size: 19)).foregroundStyle(Color.dim).frame(width: 48, height: 44).contentShape(Rectangle()) }
                        .buttonStyle(PressButton()).accessibilityLabel("Каталог стикеров")
                }
                } }
                if tab == .emoji || tab == .recent {
                    Button(action: erase) { Image(systemName: "delete.left").font(.system(size: 19)).foregroundStyle(Color.dim).frame(width: 48, height: 44).contentShape(Rectangle()) }
                        .buttonStyle(PressButton()).buttonRepeatBehavior(.enabled).accessibilityLabel("Стереть")
                }
            }
            .padding(.horizontal, 10).padding(.top, 4)
            if tab == .gif { GifTab(send: sendGif) } else { ScrollView {
                VStack(spacing: 0) { // без него части одной вкладки ложатся друг на друга
                    switch tab {
                    case .recent:
                        StickerGrid(stickers: box.recentStickers, send: send)
                        EmojiGrid(emoji: box.recentEmoji, pick: type)
                    case .emoji: EmojiGroups(pick: type)
                    case .gif: EmptyView() // у гифок своя прокрутка под строкой поиска
                    case let .shared(id): StickerGrid(stickers: PackShelf.shared.mine.added.first { $0.id == id }?.items.map { .init(pack: id, id: $0.id) } ?? [], send: send)
                    case let .pack(id): StickerGrid(stickers: box.catalog?.packs.first { $0.id == id }?.stickers.map { .init(pack: id, id: $0.id) } ?? [], send: send)
                    }
                }
            }
            .id(tab) }
        }
        .frame(maxWidth: 836)
        .sheet(isPresented: $showsCatalog) { CatalogSheet() }
        .task { if model.me?.canStickers == true { await PackShelf.shared.refresh() } }
    }

    private func button(_ target: Tab, _ title: String, @ViewBuilder _ label: () -> some View) -> some View {
        Button { tab = target } label: {
            label().foregroundStyle(tab == target ? Color.link : .dim).frame(width: 48, height: 44)
                .background(tab == target ? Color.highlight : .clear, in: RoundedRectangle(cornerRadius: 13, style: .continuous))
                .contentShape(Rectangle())
        }
        .buttonStyle(PressButton())
        .accessibilityLabel(title).accessibilityAddTraits(tab == target ? .isSelected : [])
    }
}

private struct StickerGrid: View {
    let stickers: [StickerID]
    let send: (StickerID) -> Void

    var body: some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 84, maximum: 120), spacing: 6)], spacing: 6) {
            ForEach(stickers, id: \.self) { id in
                Button { send(id) } label: {
                    Group {
                        if id.isShared { SharedSticker(id: id) } else {
                            LiveArt(file: StickerBox.shared.animation(of: id), loops: nil) {
                                if let still = StickerBox.shared.still(id) { Image(uiImage: still).resizable().scaledToFit() }
                            }
                        }
                    }
                    .aspectRatio(1, contentMode: .fit).contentShape(Rectangle())
                }
                .buttonStyle(PressButton())
                .accessibilityLabel("Стикер: \(StickerBox.shared.catalog?.sticker(id)?.text ?? "")")
            }
        }
        .padding(.horizontal, 12).padding(.vertical, 8)
    }
}

struct EmojiGroups: View {
    let pick: (String) -> Void
    var body: some View {
        ForEach(StickerBox.shared.catalog?.emoji ?? [], id: \.title) { group in
            Text(group.title).font(.footnote.weight(.semibold)).foregroundStyle(Color.dim).frame(maxWidth: .infinity, alignment: .leading).padding(.horizontal, 16).padding(.top, 8)
            EmojiGrid(emoji: group.items.map(\.e), pick: pick)
        }
    }
}

private struct EmojiGrid: View {
    let emoji: [String]
    let pick: (String) -> Void

    var body: some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 44), spacing: 0)], spacing: 0) {
            ForEach(emoji, id: \.self) { sign in
                Button { pick(sign) } label: {
                    // В сетке обычные символы: сотня анимаций сразу разрядила бы телефон.
                    Group { if StickerBox.shared.canDraw(sign) { Text(sign).font(.system(size: 32)) } else { EmojiArt(emoji: sign, size: 36, loops: 0) } }
                        .frame(maxWidth: .infinity, minHeight: 46).contentShape(Rectangle())
                }
                .buttonStyle(PressButton())
            }
        }
        .padding(.horizontal, 10)
    }
}

/// Любая реакция из набора, если быстрых не хватило.
struct ReactionSheet: View {
    @Environment(\.dismiss) private var dismiss
    let react: (String) -> Void

    var body: some View {
        NavigationStack {
            ScrollView {
                EmojiGroups { emoji in
                    react(emoji)
                    dismiss()
                }
                .padding(.bottom, 20)
            }
            .background(Backdrop())
            .navigationTitle("Реакция").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } } }
        }
        .presentationDetents([.medium, .large])
    }
}

struct AboutScreen: View {
    private static let parts: [(name: String, detail: String, link: String)] = [
        ("Noto Emoji", "Анимированные эмодзи. © Google, лицензия CC BY 4.0, файлы не изменены.", "https://creativecommons.org/licenses/by/4.0/"),
        ("Lottie", "Проигрывает анимации. © Airbnb, лицензия Apache 2.0.", "https://github.com/airbnb/lottie-ios"),
        ("Matrix Rust SDK", "Переписка и сквозное шифрование. Лицензия Apache 2.0.", "https://github.com/matrix-org/matrix-rust-sdk"),
        ("KLIPY", "База гифок. Поиск и картинки телефон берёт прямо оттуда, поэтому KLIPY видит слова поиска, адрес в интернете и какие гифки открыты. Переписку и имена не видит.", "https://klipy.com"),
        ("libwebp", "Сохраняет стикеры. © Google, лицензия BSD.", "https://chromium.googlesource.com/webm/libwebp"),
        ("WebRTC", "Звонки. © Авторы WebRTC, лицензия BSD.", "https://webrtc.org"),
    ]

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Рядом").font(.title.bold())
                    Text("Версия \(AppInfo.version)").font(.subheadline).foregroundStyle(Color.dim)
                }
                Text("Стикеры «Ря и Дом», «Кот Батон» и «Овощебаза» сделаны специально для «Рядом».").font(.callout)
                SectionTitle("Чужие работы внутри приложения")
                ForEach(Self.parts, id: \.name) { part in
                    VStack(alignment: .leading, spacing: 2) {
                        Text(part.name).font(.callout.weight(.semibold))
                        Text(part.detail).font(.subheadline).foregroundStyle(Color.dim)
                        if let url = URL(string: part.link) { Link("Подробнее", destination: url).font(.subheadline).frame(minHeight: 32) }
                    }
                }
            }
            .foregroundStyle(Color.ink)
            .padding(20).frame(maxWidth: .infinity, alignment: .leading)
        }
        .background(Backdrop())
        .navigationTitle("О приложении").navigationBarTitleDisplayMode(.inline)
    }
}

#if DEBUG
/// Все живые эмодзи на одном экране, чтобы увидеть, правильно ли их рисует Lottie.
struct EmojiCheck: View {
    let page: Int
    var body: some View {
        let all = (StickerBox.shared.catalog?.emoji ?? []).flatMap(\.items).map(\.e)
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 2), count: 6), spacing: 2) {
            ForEach(Array(all.dropFirst(page * 66).prefix(66)), id: \.self) { EmojiArt(emoji: $0, size: 58, loops: nil) }
        }
    }
}
#endif
