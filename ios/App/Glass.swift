import SwiftUI

// Внешний вид «Рядом»: тёплый рассвет над тёмной хвоей. Стекло только у плавающих
// элементов управления; под текстом всегда плотная подложка, чтобы его было легко читать.

extension Color {
    static func adaptive(_ light: UInt32, _ dark: UInt32) -> Color {
        Color(uiColor: UIColor { traits in
            let v = traits.userInterfaceStyle == .dark ? dark : light
            return UIColor(red: CGFloat(v >> 16 & 255) / 255, green: CGFloat(v >> 8 & 255) / 255, blue: CGFloat(v & 255) / 255, alpha: 1)
        })
    }
    static let accent = adaptive(0x0B6E5D, 0x57D3B4)
    static let onAccent = adaptive(0xFFFFFF, 0x04231C)
    static let bubbleOwn = adaptive(0x0B6E5D, 0x12594C)
    static let bubbleOther = adaptive(0xFFFFFF, 0x24302E)
    static let surface = adaptive(0xFFFFFF, 0x1A2523)
    static let callEnd = adaptive(0xD63A2F, 0xE5493D)
}

extension ShapeStyle where Self == Color { static var accent: Color { Color.accent } }

struct Backdrop: View {
    @Environment(\.accessibilityReduceTransparency) private var plain
    var body: some View {
        ZStack {
            Color.adaptive(0xF3F5EF, 0x0B1412)
            if !plain { glow }
        }
        .ignoresSafeArea()
        .accessibilityHidden(true)
    }

    private var glow: some View {
        GeometryReader { g in
            Circle().fill(Color.adaptive(0xFFD9B8, 0x5A3420)).frame(width: g.size.width * 1.1)
                .position(x: g.size.width * 0.95, y: g.size.height * 0.02)
            Circle().fill(Color.adaptive(0xBFE3D6, 0x0F4A3E)).frame(width: g.size.width * 1.2)
                .position(x: g.size.width * 0.05, y: g.size.height * 0.95)
        }
        .blur(radius: 90)
        .opacity(0.75)
    }
}

extension View {
    /// Настоящий Liquid Glass на iOS 26 и новее, размытый материал на старых iPhone.
    func glass(_ shape: some Shape = Capsule(), tint: Color? = nil, interactive: Bool = false) -> some View {
        modifier(GlassSurface(shape: AnyShape(shape), tint: tint, interactive: interactive))
    }

    func card() -> some View { modifier(CardSurface()) }

    func clearList() -> some View { scrollContentBackground(.hidden).background(Backdrop()) }
}

private struct GlassSurface: ViewModifier {
    @Environment(\.accessibilityReduceTransparency) private var opaque
    @Environment(\.colorSchemeContrast) private var contrast
    let shape: AnyShape
    let tint: Color?
    let interactive: Bool

    func body(content: Content) -> some View {
        // Системное стекло само учитывает «Понижение прозрачности» и «Увеличение контраста».
        if #available(iOS 26, *) {
            content.glassEffect(.regular.tint(tint).interactive(interactive), in: shape)
        } else {
            content
                .background(fill, in: shape)
                .overlay(shape.stroke(contrast == .increased ? Color.primary : .white.opacity(0.25), lineWidth: contrast == .increased ? 1 : 0.5))
        }
    }

    private var fill: AnyShapeStyle {
        if let tint { return AnyShapeStyle(tint) }
        return opaque ? AnyShapeStyle(Color.surface) : AnyShapeStyle(.regularMaterial)
    }
}

private struct CardSurface: ViewModifier {
    @Environment(\.accessibilityReduceTransparency) private var opaque
    @Environment(\.colorSchemeContrast) private var contrast
    private let shape = RoundedRectangle(cornerRadius: 26, style: .continuous)

    func body(content: Content) -> some View {
        content
            .background(Color.surface.opacity(opaque ? 1 : 0.86), in: shape)
            .overlay(shape.stroke(Color.primary, lineWidth: 1).opacity(contrast == .increased ? 1 : 0))
    }
}

/// Соседние стеклянные кнопки сливаются и отражают друг друга.
struct GlassGroup<Content: View>: View {
    let spacing: CGFloat
    @ViewBuilder let content: Content
    var body: some View {
        if #available(iOS 26, *) { GlassEffectContainer(spacing: spacing) { content } } else { content }
    }
}

struct BigButton: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    @Environment(\.accessibilityReduceMotion) private var still
    var quiet = false
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.title3.weight(.semibold))
            .frame(maxWidth: .infinity, minHeight: 60)
            .foregroundStyle(quiet ? Color.primary : Color.onAccent)
            .glass(Capsule(), tint: quiet ? nil : .accent, interactive: true)
            .opacity(enabled ? 1 : 0.5)
            .scaleEffect(configuration.isPressed && !still ? 0.97 : 1)
            .animation(.snappy(duration: 0.2), value: configuration.isPressed)
            .sensoryFeedback(.impact(weight: .light), trigger: configuration.isPressed) { _, pressed in pressed }
    }
}

struct RoundButton: View {
    let icon: String
    let title: String
    var size: CGFloat = 72
    var tint: Color?
    var foreground: Color = .primary
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: icon)
                .font(.system(size: size * 0.38, weight: .semibold))
                .foregroundStyle(foreground)
                .frame(width: size, height: size)
                .contentTransition(.symbolEffect(.replace))
                .glass(Circle(), tint: tint, interactive: true)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
    }
}

struct Wordmark: View {
    var size: CGFloat
    var body: some View {
        // Две буквы «я» и «о» светлее: два окна, где горит свет.
        HStack(spacing: 0) {
            Text("Р"); Text("я").foregroundStyle(.accent); Text("д"); Text("о").foregroundStyle(.accent); Text("м")
        }
        .font(.system(size: size, weight: .bold, design: .rounded))
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Рядом")
    }
}

struct Avatar: View {
    let name: String
    let id: String
    var size: CGFloat = 56

    private static let palette: [(UInt32, UInt32)] = [(0x0B6E5D, 0x4FB79A), (0xB4532A, 0xE9965F), (0x3D5A98, 0x7FA0DB), (0x7A4B86, 0xBA87C6), (0x8A6A1E, 0xCFA74A), (0xA63D55, 0xDD7C90)]
    private var colors: (UInt32, UInt32) {
        // Собственный хеш: стандартный меняется при каждом запуске.
        Self.palette[Int(id.utf8.reduce(UInt32(7)) { ($0 &* 31) &+ UInt32($1) } % UInt32(Self.palette.count))]
    }
    private var initials: String { name.split(separator: " ").prefix(2).compactMap(\.first).map(String.init).joined().uppercased() }

    var body: some View {
        Circle()
            .fill(LinearGradient(colors: [Color.adaptive(colors.1, colors.1), Color.adaptive(colors.0, colors.0)], startPoint: .topLeading, endPoint: .bottomTrailing))
            .frame(width: size, height: size)
            .overlay(Text(initials).font(.system(size: size * 0.38, weight: .semibold, design: .rounded)).foregroundStyle(.white))
            .accessibilityHidden(true)
    }
}
