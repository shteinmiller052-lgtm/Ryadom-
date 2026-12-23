import RyadomCore
import SwiftUI

struct CallsScreen: View {
    @Environment(AppModel.self) private var model
    @State private var onlyMissed = false

    private var items: [CallHistoryItem] { model.calls.history.filter { !onlyMissed || $0.isMissed } }

    var body: some View {
        NavigationStack {
            List {
                if !model.calls.history.isEmpty {
                    Picker("Какие звонки показать", selection: $onlyMissed) {
                        Text("Все").tag(false)
                        Text("Пропущенные").tag(true)
                    }
                    .pickerStyle(.segmented).labelsHidden()
                    .padding(.horizontal, 8).padding(.bottom, 8).plainRow()
                }
                ForEach(items) { item in
                    Button {
                        if let member = model.members.first(where: { $0.userId == item.peer }) { model.calls.start(to: member) }
                    } label: { row(item) }
                        .buttonStyle(RowButton()).accessibilityHint("Позвонить").plainRow()
                }
            }
            .listStyle(.plain).clearList()
            .overlay {
                if items.isEmpty {
                    ContentUnavailableView {
                        Label(onlyMissed ? "Пропущенных нет" : "Звонков пока не было", systemImage: "phone").symbolVariant(.none)
                    } description: { Text("Позвонить можно из вкладки «Контакты» или из чата.") }
                }
            }
            .navigationTitle("Звонки").toolbarTitleDisplayMode(.inlineLarge)
        }
    }

    private func row(_ item: CallHistoryItem) -> some View {
        HStack(spacing: 12) {
            Avatar(name: model.name(of: item.peer), id: item.peer)
            VStack(alignment: .leading, spacing: 3) {
                Text(model.name(of: item.peer)).font(.callout.weight(.semibold)).foregroundStyle(item.isMissed ? Color.danger : .ink).lineLimit(1)
                HStack(spacing: 5) {
                    Image(systemName: item.direction == .outgoing ? "arrow.up.right" : "arrow.down.left").font(.caption)
                    Text(details(item)).font(.subheadline)
                }
                .foregroundStyle(Color.dim)
            }
            Spacer(minLength: 6)
            Text(item.startedAt.brief).font(.footnote.monospacedDigit()).foregroundStyle(Color.dim)
            Image(systemName: "phone").font(.system(size: 18)).foregroundStyle(Color.link).accessibilityHidden(true)
        }
        .padding(.vertical, 9)
        .accessibilityElement(children: .combine)
    }

    private func details(_ item: CallHistoryItem) -> String {
        if let duration = item.duration { return Duration.seconds(duration.rounded()).formatted(.time(pattern: .minuteSecond)) }
        return item.isMissed ? "Пропущенный" : item.reason.title
    }
}

/// Экран звонка всегда тёмный: так спокойнее глазам ночью и ухо не подсвечивается.
struct CallScreen: View {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityReduceMotion) private var still
    @Environment(\.accessibilityReduceTransparency) private var plain
    let call: CallCenter.Call

    var body: some View {
        ZStack {
            background
            VStack(spacing: 10) {
                Spacer()
                PulsingAvatar(name: call.name, id: call.peer, isPulsing: call.machine.phase == .ringing).padding(.bottom, 16)
                Text(call.name).font(.system(size: 29, weight: .bold)).multilineTextAlignment(.center).minimumScaleFactor(0.7).lineLimit(2)
                if let start = call.connectedAt, call.machine.phase == .active {
                    Text(start, style: .timer).font(.body.monospacedDigit())
                } else {
                    Text(call.statusText).font(.body).multilineTextAlignment(.center)
                }
                Label("Сквозное шифрование", systemImage: "lock").symbolVariant(.none).font(.footnote).opacity(0.85)
                Spacer()
                Spacer()
                HStack(alignment: .top, spacing: 20) {
                    button("Микрофон", call.isMuted ? "mic.slash" : "mic", isOn: call.isMuted, hint: call.isMuted ? "Включить микрофон" : "Выключить микрофон") { model.calls.toggleMute() }
                    button("Громко", "speaker.wave.2", isOn: call.isSpeaker, hint: call.isSpeaker ? "Выключить громкую связь" : "Включить громкую связь") { model.calls.toggleSpeaker() }
                    button("Завершить", "phone.down", fill: .danger, hint: "Завершить звонок") { model.calls.hangUp() }
                }
                .padding(.bottom, 28)
            }
            .foregroundStyle(.white)
            .padding(24)
        }
        .animation(still ? nil : .smooth(duration: 0.22), value: call.statusText)
        .onAppear { UIDevice.current.isProximityMonitoringEnabled = true }
        .onDisappear { UIDevice.current.isProximityMonitoringEnabled = false }
    }

    private var background: some View {
        Color.hex(0x17212B)
            .overlay {
                if !plain, let photo = PhotoStore.shared.image(of: call.peer) {
                    Image(uiImage: photo).resizable().scaledToFill().blur(radius: 40, opaque: true).overlay(Color.black.opacity(0.5))
                }
            }
            .clipped()
            .ignoresSafeArea()
            .accessibilityHidden(true)
    }

    private func button(_ title: String, _ icon: String, isOn: Bool = false, fill: Color? = nil, hint: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 8) {
                Image(systemName: icon).font(.system(size: 24)).foregroundStyle(isOn ? Color.hex(0x111827) : .white)
                    .contentTransition(.symbolEffect(.replace))
                    .frame(width: 62, height: 62)
                    .background(fill ?? (isOn ? .white : .white.opacity(0.18)), in: RoundedRectangle(cornerRadius: 22, style: .continuous))
                Text(title).font(.footnote).lineLimit(1).minimumScaleFactor(0.7)
            }
            .frame(width: 84)
        }
        .buttonStyle(PressButton())
        .accessibilityLabel(hint)
    }
}

private struct PulsingAvatar: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let name: String
    let id: String
    let isPulsing: Bool
    @State private var phase = false

    var body: some View {
        Avatar(name: name, id: id, size: 150)
            .background {
                if isPulsing, !reduceMotion {
                    Circle().stroke(Color.accent, lineWidth: 2).scaleEffect(phase ? 1.45 : 1).opacity(phase ? 0 : 0.8)
                        .animation(.easeOut(duration: 1.8).repeatForever(autoreverses: false), value: phase)
                        .onAppear { phase = true }
                }
            }
    }
}
