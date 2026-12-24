import SwiftUI

// Внешний вид «Рядом»: светлые плоские экраны, синий только у действий.
// Стекло у плавающих элементов управления; под текстом сообщений всегда плотная подложка.

extension Color {
    private static func ui(_ v: UInt32) -> UIColor {
        UIColor(red: CGFloat(v >> 16 & 255) / 255, green: CGFloat(v >> 8 & 255) / 255, blue: CGFloat(v & 255) / 255, alpha: 1)
    }

    static func hex(_ v: UInt32) -> Color { Color(uiColor: ui(v)) }

    static func adaptive(_ light: UInt32, _ dark: UInt32, strong: (UInt32, UInt32)? = nil) -> Color {
        Color(uiColor: UIColor { traits in
            let pair = traits.accessibilityContrast == .high ? strong ?? (light, dark) : (light, dark)
            return ui(traits.userInterfaceStyle == .dark ? pair.1 : pair.0)
        })
    }

    /// Значки, кольца, переключатели.
    static let accent = hex(0x3390EC)
    /// Кнопки с белым текстом и счётчики.
    static let deep = hex(0x2481CC)
    static let link = adaptive(0x2481CC, 0x6CB4F5)
    static let canvas = adaptive(0xFFFFFF, 0x17212B)
    static let wall = adaptive(0xF1F3F5, 0x101922)
    static let field = adaptive(0xF1F3F5, 0x242F3D)
    static let panel = adaptive(0xFFFFFF, 0x242F3D)
    static let ink = adaptive(0x111827, 0xF4F7FA)
    static let dim = adaptive(0x8A99A8, 0x8A99A8, strong: (0x56636F, 0xC2CDD8))
    static let bubbleOther = panel
    static let bubbleOwn = adaptive(0xDCEDFD, 0x2B5F93)
    static let bubbleOwnDim = adaptive(0x5D7F9E, 0xC3DDF5, strong: (0x36536D, 0xE6F2FD))
    static let tick = adaptive(0x2481CC, 0xA9D5FF)
    static let danger = hex(0xE5484D)
    /// Выбранная строка, реакции, цитаты.
    static let highlight = Color(uiColor: UIColor { ui(0x3390EC).withAlphaComponent($0.userInterfaceStyle == .dark ? 0.22 : 0.12) })
    static let pressed = Color(uiColor: UIColor { $0.userInterfaceStyle == .dark ? UIColor(white: 1, alpha: 0.06) : UIColor(white: 0, alpha: 0.05) })
}

// MARK: Настройки оформления

enum Theme: String, CaseIterable, Identifiable {
    case light, dark, system
    var id: String { rawValue }
    var title: String {
        switch self {
        case .light: "Светлая"
        case .dark: "Тёмная"
        case .system: "Системная"
        }
    }
    var scheme: ColorScheme? {
        switch self {
        case .light: .light
        case .dark: .dark
        case .system: nil
        }
    }
}

/// Имена настроек в одном месте, чтобы экраны не разошлись.
enum LookKey {
    static let theme = "theme", textSize = "textSize", pattern = "pattern"
}

extension EnvironmentValues {
    /// Широкий экран: слева список, справа чат.
    @Entry var isWide = false
}

// MARK: Фон

struct Backdrop: View {
    var body: some View { Color.canvas.ignoresSafeArea().accessibilityHidden(true) }
}

/// Фон переписки с едва заметным рисунком.
struct ChatWall: View {
    @AppStorage(LookKey.pattern) private var pattern = true
    @Environment(\.colorScheme) private var scheme
    private static let icons = ["house", "cup.and.saucer", "snowflake", "window.casement", "leaf"]

    var body: some View {
        ZStack {
            Color.wall
            if pattern {
                Canvas { context, size in
                    let step: CGFloat = 92
                    let pictures = Self.icons.map { name in
                        var picture = context.resolve(Image(systemName: name))
                        picture.shading = .color(scheme == .dark ? .white : .black)
                        return picture
                    }
                    context.opacity = 0.05
                    for row in 0 ... Int(size.height / step) {
                        for column in 0 ... Int(size.width / step) + 1 {
                            let picture = pictures[(row * 2 + column) % pictures.count]
                            let height: CGFloat = 28, width = height * picture.size.width / max(picture.size.height, 1)
                            var spot = context
                            spot.translateBy(x: CGFloat(column) * step + (row.isMultiple(of: 2) ? 22 : -22), y: CGFloat(row) * step + 44)
                            spot.rotate(by: .degrees(Double((row * 7 + column * 5) % 5 - 2) * 7))
                            spot.draw(picture, in: CGRect(x: -width / 2, y: -height / 2, width: width, height: height))
                        }
                    }
                }
            }
        }
        .ignoresSafeArea()
        .accessibilityHidden(true)
    }
}

// MARK: Поверхности

extension View {
    /// Настоящий Liquid Glass на iOS 26 и новее, размытый материал на старых iPhone.
    func glass(_ shape: some Shape) -> some View { modifier(GlassSurface(shape: AnyShape(shape))) }

    /// Спокойная подложка для полей ввода и вставок.
    func card() -> some View { modifier(CardSurface()) }

    func clearList() -> some View { scrollContentBackground(.hidden).background(Backdrop()) }

    /// Невысокая строка поиска под заголовком. Системная заметно выше и своей высоты менять не даёт.
    func searchField(_ text: Binding<String>) -> some View { modifier(SearchBar(text: text)) }

    /// Строка списка без разделителей на фоне экрана.
    func plainRow() -> some View {
        listRowBackground(Color.clear).listRowSeparator(.hidden).listRowInsets(EdgeInsets(top: 0, leading: 8, bottom: 0, trailing: 8))
    }
}

private struct SearchBar: ViewModifier {
    @Binding var text: String
    @FocusState private var isFocused: Bool

    func body(content: Content) -> some View {
        if #available(iOS 26, *) {
            content.scrollDismissesKeyboard(.immediately).safeAreaBar(edge: .top, spacing: 0) { field }
        } else {
            content.scrollDismissesKeyboard(.immediately).safeAreaInset(edge: .top, spacing: 0) { field.background(Color.canvas) }
        }
    }

    private var field: some View {
        HStack(spacing: 7) {
            Image(systemName: "magnifyingglass").font(.system(size: 15, weight: .medium)).foregroundStyle(Color.dim).accessibilityHidden(true)
            TextField("Найти", text: $text).font(.callout).foregroundStyle(Color.ink)
                .focused($isFocused).submitLabel(.search).autocorrectionDisabled()
                .accessibilityAddTraits(.isSearchField)
            if !text.isEmpty {
                Button { text = "" } label: { Image(systemName: "xmark.circle.fill").font(.system(size: 16)).foregroundStyle(Color.dim).frame(width: 36, height: 36).contentShape(Rectangle()) }
                    .buttonStyle(.plain).accessibilityLabel("Очистить")
            }
        }
        .padding(.leading, 12).padding(.trailing, text.isEmpty ? 12 : 0)
        .frame(maxWidth: .infinity, minHeight: 36)
        .background(Color.field, in: Capsule())
        .padding(.vertical, 4)
        .contentShape(Rectangle())
        .onTapGesture { isFocused = true }
        .padding(.horizontal, 16).padding(.bottom, 4)
    }
}

/// Небольшие капсулы вместо широкого переключателя.
struct Chips<Value: Hashable>: View {
    let items: [(value: Value, title: String)]
    @Binding var chosen: Value

    var body: some View {
        HStack(spacing: 8) {
            ForEach(items, id: \.value) { item in
                let isOn = item.value == chosen
                Button { chosen = item.value } label: {
                    Text(item.title).font(.footnote.weight(.semibold)).foregroundStyle(isOn ? .white : Color.ink)
                        .padding(.horizontal, 14).frame(minHeight: 30)
                        .background(isOn ? Color.deep : .field, in: Capsule())
                        .padding(.vertical, 7).contentShape(Rectangle())
                }
                .buttonStyle(PressButton()).accessibilityAddTraits(isOn ? .isSelected : [])
            }
        }
    }
}

private struct GlassSurface: ViewModifier {
    @Environment(\.accessibilityReduceTransparency) private var opaque
    @Environment(\.colorSchemeContrast) private var contrast
    let shape: AnyShape

    func body(content: Content) -> some View {
        // Системное стекло само учитывает «Понижение прозрачности» и «Увеличение контраста».
        if #available(iOS 26, *) {
            content.glassEffect(.regular, in: shape)
        } else {
            content
                .background(opaque ? AnyShapeStyle(Color.panel) : AnyShapeStyle(.regularMaterial), in: shape)
                .overlay(shape.stroke(Color.ink.opacity(contrast == .increased ? 1 : 0.08), lineWidth: contrast == .increased ? 1 : 0.5))
                .shadow(color: .black.opacity(0.07), radius: 10, y: 4)
        }
    }
}

private struct CardSurface: ViewModifier {
    @Environment(\.colorSchemeContrast) private var contrast
    private let shape = RoundedRectangle(cornerRadius: 16, style: .continuous)

    func body(content: Content) -> some View {
        content
            .background(Color.field, in: shape)
            .overlay(shape.stroke(Color.ink, lineWidth: 1).opacity(contrast == .increased ? 1 : 0))
    }
}

// MARK: Кнопки

struct BigButton: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    @Environment(\.accessibilityReduceMotion) private var still
    var quiet = false

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.headline)
            .frame(maxWidth: .infinity, minHeight: 52)
            .foregroundStyle(quiet ? Color.link : .white)
            .background(quiet ? Color.highlight : .deep, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
            .contentShape(Rectangle())
            .opacity(enabled ? 1 : 0.45)
            .scaleEffect(configuration.isPressed && !still ? 0.98 : 1)
            .animation(still ? nil : .snappy(duration: 0.18), value: configuration.isPressed)
            .sensoryFeedback(.impact(weight: .light), trigger: configuration.isPressed) { _, pressed in pressed }
    }
}

/// Строка списка: подсвечивается под пальцем и остаётся подсвеченной, если выбрана.
struct RowButton: ButtonStyle {
    var isSelected = false
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .padding(.horizontal, 8)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(isSelected ? Color.highlight : configuration.isPressed ? .pressed : .clear, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
            .contentShape(Rectangle())
            .animation(.easeOut(duration: 0.18), value: configuration.isPressed)
    }
}

/// Плавающая и прочие сжимающиеся под пальцем кнопки.
struct PressButton: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var still
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .contentShape(Rectangle()) // нажимается вся кнопка, а не только рисунок на ней
            .opacity(enabled ? 1 : 0.45)
            .scaleEffect(configuration.isPressed && !still ? 0.93 : 1)
            .animation(still ? nil : .snappy(duration: 0.18), value: configuration.isPressed)
    }
}

/// Строка с контурным значком: настройки и профиль.
struct InfoRow: View {
    let icon: String
    let title: String
    var detail: String?
    var value: String?
    var tint = Color.link

    var body: some View {
        HStack(spacing: 14) {
            Image(systemName: icon).font(.system(size: 20)).foregroundStyle(tint).frame(width: 28)
            VStack(alignment: .leading, spacing: 1) {
                Text(title).font(.callout).foregroundStyle(tint == .danger ? Color.danger : .ink)
                if let detail { Text(detail).font(.footnote).foregroundStyle(Color.dim) }
            }
            Spacer(minLength: 8)
            if let value { Text(value).font(.subheadline).foregroundStyle(Color.dim) }
        }
        .padding(.vertical, 8)
        .frame(minHeight: 54)
        .multilineTextAlignment(.leading)
        .accessibilityElement(children: .combine)
    }
}

struct SectionTitle: View {
    let text: String
    init(_ text: String) { self.text = text }
    var body: some View {
        Text(text).font(.footnote.weight(.semibold)).foregroundStyle(Color.dim)
            .frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityAddTraits(.isHeader)
    }
}

struct Wordmark: View {
    var size: CGFloat
    var body: some View {
        Text("Рядом").font(.system(size: size, weight: .bold)).tracking(-size * 0.025).foregroundStyle(Color.link)
    }
}

// MARK: Портрет

struct Avatar: View {
    let name: String
    let id: String
    var size: CGFloat = 54

    private static let palette: [UInt32] = [0x3F8FD6, 0x7B6BD0, 0x2F9C95, 0xDB7F45, 0xD0618A, 0x4E9F63]
    static func color(_ id: String) -> Color {
        // Собственный хеш: стандартный меняется при каждом запуске.
        .hex(palette[Int(id.utf8.reduce(UInt32(7)) { ($0 &* 31) &+ UInt32($1) } % UInt32(palette.count))])
    }
    static func initials(_ name: String) -> String { name.split(separator: " ").prefix(2).compactMap(\.first).map(String.init).joined().uppercased() }

    var body: some View {
        ZStack {
            if let photo = PhotoStore.shared.image(of: id, large: size > 110) {
                Image(uiImage: photo).resizable().scaledToFill()
            } else {
                Rectangle().fill(Self.color(id).gradient)
                Text(Self.initials(name)).font(.system(size: size * 0.36, weight: .semibold)).foregroundStyle(.white)
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
        .accessibilityHidden(true)
        .task(id: id) { await PhotoStore.shared.refresh(id) }
    }
}
