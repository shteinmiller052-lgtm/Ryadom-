import RyadomCore
import SwiftUI

struct CallsScreen: View {
    @Environment(AppModel.self) private var model
    @State private var onlyMissed = false

    private var items: [CallHistoryItem] { model.calls.history.filter { !onlyMissed || $0.isMissed } }

    var body: some View {
        NavigationStack {
            List(items) { item in
                Button {
                    if let member = model.members.first(where: { $0.userId == item.peer }) { model.calls.start(to: member) }
                } label: {
                    HStack(spacing: 14) {
                        Avatar(name: model.name(of: item.peer), id: item.peer)
                        VStack(alignment: .leading, spacing: 3) {
                            Text(model.name(of: item.peer)).font(.title3.weight(.semibold)).foregroundStyle(item.isMissed ? Color.callEnd : .primary)
                            Label(details(item), systemImage: item.direction == .outgoing ? "arrow.up.right" : "arrow.down.left").font(.subheadline).foregroundStyle(.secondary)
                        }
                        Spacer()
                        Text(item.startedAt, format: .dateTime.day().month(.abbreviated).hour().minute()).font(.subheadline).foregroundStyle(.secondary)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain).accessibilityHint("Позвонить")
                .listRowBackground(Color.clear).listRowSeparator(.hidden)
            }
            .listStyle(.plain).clearList()
            .overlay { if items.isEmpty { ContentUnavailableView(onlyMissed ? "Пропущенных нет" : "Звонков пока не было", systemImage: "phone", description: Text("Позвонить можно из вкладки «Контакты».")) } }
            .navigationTitle("Звонки")
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Toggle("Пропущенные", isOn: $onlyMissed.animation()).toggleStyle(.button)
                }
            }
        }
    }

    private func details(_ item: CallHistoryItem) -> String {
        if let duration = item.duration { return Duration.seconds(duration.rounded()).formatted(.time(pattern: .minuteSecond)) }
        return item.isMissed ? "Пропущенный" : item.reason.title
    }
}

struct CallScreen: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        if let call = model.calls.current {
            ZStack {
                Backdrop()
                VStack(spacing: 18) {
                    Spacer()
                    PulsingAvatar(name: call.name, id: call.peer, isPulsing: call.machine.phase == .ringing)
                    Text(call.name).font(.system(.largeTitle, design: .rounded).bold()).multilineTextAlignment(.center)
                    if let start = call.connectedAt, call.machine.phase == .active {
                        Text(start, style: .timer).font(.title2.monospacedDigit()).contentTransition(.numericText())
                    } else {
                        Text(call.statusText).font(.title2).foregroundStyle(.secondary).multilineTextAlignment(.center)
                    }
                    Label("Сквозное шифрование", systemImage: "lock.fill").font(.subheadline).foregroundStyle(.secondary)
                    Spacer()
                    GlassGroup(spacing: 24) {
                        HStack(spacing: 28) {
                            labelled(call.isMuted ? "Включить микрофон" : "Микрофон") {
                                RoundButton(icon: call.isMuted ? "mic.slash.fill" : "mic.fill", title: call.isMuted ? "Включить микрофон" : "Выключить микрофон",
                                            tint: call.isMuted ? .accent : nil, foreground: call.isMuted ? .onAccent : .primary) { model.calls.toggleMute() }
                            }
                            labelled("Завершить") {
                                RoundButton(icon: "phone.down.fill", title: "Завершить звонок", size: 88, tint: .callEnd, foreground: .white) { model.calls.hangUp() }
                            }
                            labelled("Громко") {
                                RoundButton(icon: "speaker.wave.3.fill", title: "Громкая связь", tint: call.isSpeaker ? .accent : nil,
                                            foreground: call.isSpeaker ? .onAccent : .primary) { model.calls.toggleSpeaker() }
                            }
                        }
                    }
                    .padding(.bottom, 36)
                }
                .padding(24)
            }
            .animation(.smooth, value: call.statusText)
            .onAppear { UIDevice.current.isProximityMonitoringEnabled = true }
            .onDisappear { UIDevice.current.isProximityMonitoringEnabled = false }
        }
    }

    private func labelled(_ text: String, @ViewBuilder _ button: () -> some View) -> some View {
        VStack(spacing: 10) {
            button()
            Text(text).font(.footnote).multilineTextAlignment(.center).frame(width: 88).fixedSize(horizontal: false, vertical: true).accessibilityHidden(true)
        }
    }
}

private struct PulsingAvatar: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let name: String
    let id: String
    let isPulsing: Bool
    @State private var phase = false

    var body: some View {
        Avatar(name: name, id: id, size: 180)
            .background {
                if isPulsing, !reduceMotion {
                    Circle().stroke(.accent, lineWidth: 3).scaleEffect(phase ? 1.5 : 1).opacity(phase ? 0 : 0.7)
                        .animation(.easeOut(duration: 1.8).repeatForever(autoreverses: false), value: phase)
                        .onAppear { phase = true }
                }
            }
    }
}
