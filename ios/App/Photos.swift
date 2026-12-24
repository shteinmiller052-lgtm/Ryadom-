import ImageIO
import Observation
import PhotosUI
import SwiftUI

/// Портреты людей. Фото, которое человек поставил себе сам, приходит с сервера.
/// Фото, которое для контакта выбрали вы, остаётся на этом телефоне и показывается вместо него.
@MainActor @Observable
final class PhotoStore {
    static let shared = PhotoStore()

    /// Меняется, когда у человека сменилось фото: экраны перечитывают картинку.
    private var versions: [String: Int] = [:]
    @ObservationIgnored private var small: [String: UIImage?] = [:]
    @ObservationIgnored private let large = NSCache<NSString, UIImage>()
    @ObservationIgnored private var addresses: [String: String]
    @ObservationIgnored private var nextCheck: [String: Date] = [:]
    @ObservationIgnored var address: ((String) async throws -> String?)?
    @ObservationIgnored var download: ((String) async throws -> Data)?

    private static var folder: URL { SharedStore.root.appendingPathComponent("photos", isDirectory: true) }
    private enum Kind: String { case own, chosen }

    private init() { addresses = SharedStore.read([String: String].self, "photos/index.json") ?? [:] }

    private static func file(_ user: String, _ kind: Kind) -> URL {
        folder.appendingPathComponent(Data(user.utf8).base64EncodedString().replacingOccurrences(of: "/", with: "_") + "." + kind.rawValue + ".jpg")
    }

    // MARK: Показ

    func image(of user: String, large wantsLarge: Bool = false) -> UIImage? {
        _ = versions[user]
        if wantsLarge, let ready = large.object(forKey: user as NSString) { return ready }
        if !wantsLarge, let ready = small[user] { return ready }
        let full = [Kind.chosen, .own].lazy.compactMap { UIImage(contentsOfFile: Self.file(user, $0).path) }.first
        if wantsLarge {
            if let full { large.setObject(full, forKey: user as NSString) }
            return full
        }
        let thumb = full?.preparingThumbnail(of: CGSize(width: 330, height: 330))
        small[user] = .some(thumb)
        return thumb
    }

    func hasChosen(for user: String) -> Bool {
        _ = versions[user]
        return FileManager.default.fileExists(atPath: Self.file(user, .chosen).path)
    }

    /// Спрашивает сервер о новом фото не чаще раза в десять минут на человека.
    func refresh(_ user: String) async {
        guard let address, let download, nextCheck[user] ?? .distantPast < .now else { return }
        nextCheck[user] = .now + 600
        do {
            let current = try await address(user)
            guard current != addresses[user] else { return }
            var photo: UIImage?
            if let current {
                photo = UIImage.reduced(try await download(current), to: 960)
                guard photo != nil else { return } // файл не похож на картинку
            }
            save(photo, user, .own)
            addresses[user] = current
            SharedStore.write(addresses, "photos/index.json")
        } catch { nextCheck[user] = .now + 30 }
    }

    /// Проверить фото при следующем показе, не дожидаясь десяти минут.
    func recheck(_ id: String) { nextCheck[id] = nil }

    // MARK: Изменения

    func choose(_ photo: UIImage?, for user: String) { save(photo, user, .chosen) }

    /// Своё фото уже отправлено: показываем сразу, не скачивая обратно.
    func setOwn(_ photo: UIImage?, for user: String) {
        save(photo, user, .own)
        nextCheck[user] = nil
    }

    private func save(_ photo: UIImage?, _ user: String, _ kind: Kind) {
        let file = Self.file(user, kind)
        if let data = photo?.jpegData(compressionQuality: 0.85) {
            try? FileManager.default.createDirectory(at: Self.folder, withIntermediateDirectories: true)
            try? data.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        } else { try? FileManager.default.removeItem(at: file) }
        small[user] = nil
        large.removeObject(forKey: user as NSString)
        versions[user, default: 0] += 1
    }

    func wipe() {
        try? FileManager.default.removeItem(at: Self.folder)
        small = [:]
        large.removeAllObjects()
        addresses = [:]
        nextCheck = [:]
        versions = [:]
    }
}

extension UIImage {
    /// Уменьшает при чтении, не разворачивая в памяти снимок целиком. Поворот из камеры учитывается.
    static func reduced(_ data: Data, to side: CGFloat) -> UIImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                  kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
                  kCGImageSourceThumbnailMaxPixelSize: side,
              ] as CFDictionary) else { return nil }
        return UIImage(cgImage: image)
    }
}

// MARK: Выбор и кадрирование

extension View {
    /// Системный выбор фото, затем кадрирование. Доступа ко всей медиатеке приложение не получает.
    func photoPicker(isPresented: Binding<Bool>, done: @escaping (UIImage) -> Void) -> some View {
        modifier(PhotoFlow(isPresented: isPresented, done: done))
    }
}

private struct PhotoFlow: ViewModifier {
    struct Picked: Identifiable {
        let id = UUID()
        let image: UIImage
    }

    @Binding var isPresented: Bool
    let done: (UIImage) -> Void
    @State private var item: PhotosPickerItem?
    @State private var picked: Picked?
    @State private var isBroken = false

    func body(content: Content) -> some View {
        content
            .photosPicker(isPresented: $isPresented, selection: $item, matching: .images)
            .onChange(of: item) { _, new in
                guard let new else { return }
                item = nil // то же фото можно выбрать ещё раз
                Task {
                    if let data = try? await new.loadTransferable(type: Data.self), let image = UIImage.reduced(data, to: 2400) {
                        picked = Picked(image: image)
                    } else { isBroken = true }
                }
            }
            .sheet(item: $picked) { CropScreen(image: $0.image, done: done) }
            .alert("Не получилось открыть фото", isPresented: $isBroken) { Button("Понятно") {} } message: { Text("Выберите другое. Если оно хранится в iCloud, проверьте интернет.") }
    }
}

struct CropScreen: View {
    @Environment(\.dismiss) private var dismiss
    let image: UIImage
    let done: (UIImage) -> Void
    @State private var scale: CGFloat = 1
    @State private var offset = CGSize.zero
    @State private var startScale: CGFloat?
    @State private var startOffset: CGSize?

    private static let side: CGFloat = 280

    private func size(_ scale: CGFloat) -> CGSize {
        let k = Self.side / min(image.size.width, image.size.height) * scale
        return CGSize(width: image.size.width * k, height: image.size.height * k)
    }

    /// Картинка всегда закрывает круг целиком.
    private func clamped(_ offset: CGSize, _ scale: CGFloat) -> CGSize {
        let size = size(scale), x = (size.width - Self.side) / 2, y = (size.height - Self.side) / 2
        return CGSize(width: min(max(offset.width, -x), x), height: min(max(offset.height, -y), y))
    }

    private func zoom(_ new: CGFloat) {
        let old = scale
        scale = min(max(new, 1), 4)
        offset = clamped(CGSize(width: offset.width * scale / old, height: offset.height * scale / old), scale)
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 28) {
                Image(uiImage: image).resizable()
                    .frame(width: size(scale).width, height: size(scale).height)
                    .offset(offset)
                    .frame(width: Self.side, height: Self.side)
                    .clipShape(Circle())
                    .contentShape(Circle())
                    .gesture(drag.simultaneously(with: pinch))
                    .accessibilityLabel("Выбранное фото")
                HStack(spacing: 14) {
                    Image(systemName: "photo").font(.footnote)
                    Slider(value: Binding(get: { scale }, set: { zoom($0) }), in: 1 ... 4) { Text("Масштаб") }
                    Image(systemName: "photo").font(.title3)
                }
                .foregroundStyle(Color.dim).frame(maxWidth: 320)
                Text("Передвиньте фото пальцем").font(.subheadline).foregroundStyle(Color.dim)
                Button("Готово") { done(render()); dismiss() }.buttonStyle(BigButton()).frame(maxWidth: 420)
            }
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(Backdrop())
            .navigationTitle("Фото").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } } }
        }
        .interactiveDismissDisabled() // движение вниз двигает фото, а не закрывает экран
    }

    private var drag: some Gesture {
        DragGesture()
            .onChanged { value in
                let start = startOffset ?? offset
                startOffset = start
                offset = clamped(CGSize(width: start.width + value.translation.width, height: start.height + value.translation.height), scale)
            }
            .onEnded { _ in startOffset = nil }
    }

    private var pinch: some Gesture {
        MagnifyGesture()
            .onChanged { value in
                let start = startScale ?? scale
                startScale = start
                zoom(start * value.magnification)
                startOffset = nil
            }
            .onEnded { _ in startScale = nil }
    }

    /// Новая картинка без данных о месте и времени съёмки.
    private func render() -> UIImage {
        let pixels: CGFloat = 960, k = pixels / Self.side, size = size(scale)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: CGSize(width: pixels, height: pixels), format: format).image { _ in
            image.draw(in: CGRect(x: (Self.side / 2 + offset.width - size.width / 2) * k, y: (Self.side / 2 + offset.height - size.height / 2) * k,
                                  width: size.width * k, height: size.height * k))
        }
    }
}
