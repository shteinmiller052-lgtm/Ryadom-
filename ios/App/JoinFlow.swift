import RyadomCore
import SwiftUI

/// Вход: ссылка → код → сверка цифр → администратор впускает.
struct JoinFlow: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 28) {
                Wordmark(size: 34).padding(.top, 28)
                switch model.stage {
                case .waiting: Waiting()
                case .rejected:
                    Text("Войти не получилось").font(.largeTitle.bold())
                    Text("Заявку отклонили, или приглашение устарело. Попросите прислать новое.").font(.title3)
                    Button("Ввести другое приглашение") { model.restart() }.buttonStyle(BigButton())
                case .revoked:
                    Text("Доступ этого телефона отозван").font(.largeTitle.bold())
                    Text("Переписка с него удалена. Если это ошибка, позвоните администратору семьи и попросите новое приглашение.").font(.title3)
                    Button("Понятно") { model.restart() }.buttonStyle(BigButton())
                case .needsRecovery: Recovery()
                default:
                    if let invite = model.invite { EnterCode(invite: invite) } else { PasteLink() }
                }
            }
            .padding(24)
            .frame(maxWidth: 560)
            .frame(maxWidth: .infinity)
        }
        .scrollDismissesKeyboard(.interactively)
    }
}

private struct PasteLink: View {
    @Environment(AppModel.self) private var model
    @State private var text = ""
    @State private var isWrong = false

    var body: some View {
        Text("Чат только для своих").font(.largeTitle.bold())
        Text("Сюда попадают по личному приглашению. Откройте ссылку, которую вам прислали, или вставьте её здесь.").font(.title3)
        TextField("Ссылка-приглашение", text: $text, axis: .vertical)
            .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
            .font(.title3).padding(18).card()
        if isWrong { Label("В этом тексте нет приглашения. Скопируйте ссылку целиком.", systemImage: "exclamationmark.circle").foregroundStyle(Color.callEnd) }
        Button("Продолжить") {
            if let link = InviteLink(text) { withAnimation(.smooth) { model.invite = link } } else { isWrong = true }
        }
        .buttonStyle(BigButton()).disabled(text.isEmpty)
        PasteButton(payloadType: String.self) { strings in
            Task { @MainActor in
                text = strings.first ?? ""
                if let link = InviteLink(text) { model.invite = link }
            }
        }
        .buttonBorderShape(.capsule).controlSize(.large)
    }
}

private struct EnterCode: View {
    @Environment(AppModel.self) private var model
    let invite: InviteLink
    @State private var code = ""
    @State private var error: String?
    @State private var isBusy = false
    @State private var asksBirthday = false
    @FocusState private var focused: Bool

    var body: some View {
        if asksBirthday { EnterBirthday(isBusy: isBusy, error: error) { submit($0) } } else { codeForm }
    }

    @ViewBuilder private var codeForm: some View {
        Text("Код из шести цифр").font(.largeTitle.bold())
        Text("Его называет тот, кто вас пригласил. Лучше всего по телефону.").font(.title3)
        TextField("000000", text: $code)
            .keyboardType(.numberPad).textContentType(.oneTimeCode).focused($focused)
            .font(.system(size: 44, weight: .bold, design: .rounded).monospacedDigit())
            .multilineTextAlignment(.center).padding(.vertical, 16).card()
            .onChange(of: code) { _, new in
                code = String(new.filter { $0.isASCII && $0.isNumber }.prefix(6))
                if code.count == 6 { submit() }
            }
            .onAppear { focused = true }
        if let error { Label(error, systemImage: "exclamationmark.circle").foregroundStyle(Color.callEnd) }
        Button(isBusy ? "Проверяем…" : "Продолжить", action: { submit() }).buttonStyle(BigButton()).disabled(code.count != 6 || isBusy)
        Button("Другое приглашение") { model.invite = nil }.frame(maxWidth: .infinity).font(.headline)
            .sensoryFeedback(.error, trigger: error) { $1 != nil }
    }

    private func submit(_ birthday: Birthday? = nil) {
        guard !isBusy, code.count == 6 else { return }
        isBusy = true
        error = nil
        Task {
            do { try await model.submit(invite, code: code, birthday: birthday) } catch let error as GateError where error.code == "birthday_required" {
                withAnimation(.smooth) { asksBirthday = true } // код подошёл, приглашение ещё не израсходовано
            } catch {
                self.error = error.userText
                if !asksBirthday { code = "" }
            }
            isBusy = false
        }
    }
}

private struct EnterBirthday: View {
    let isBusy: Bool
    let error: String?
    let submit: (Birthday) -> Void
    @State private var day = 1
    @State private var month = 1
    @State private var year = ""

    private static let months = ["января", "февраля", "марта", "апреля", "мая", "июня", "июля", "августа", "сентября", "октября", "ноября", "декабря"]
    private var birthday: Birthday? { year.isEmpty ? Birthday(day: day, month: month) : Int(year).flatMap { (1900 ... 2100).contains($0) ? Birthday(day: day, month: month, year: $0) : nil } }

    var body: some View {
        Text("Когда вас поздравлять?").font(.largeTitle.bold())
        Text("День рождения увидит только семья. Год можно не указывать.").font(.title3)
        HStack(spacing: 0) {
            Picker("День", selection: $day) { ForEach(1 ... 31, id: \.self) { Text("\($0)") } }
            Picker("Месяц", selection: $month) { ForEach(1 ... 12, id: \.self) { Text(Self.months[$0 - 1]) } }
        }
        .pickerStyle(.wheel).font(.title3).frame(height: 170).card()
        TextField("Год, если хотите", text: $year).keyboardType(.numberPad).font(.title3).padding(18).card()
        if birthday == nil { Text("Такой даты нет в календаре.").foregroundStyle(Color.callEnd) }
        if let error { Label(error, systemImage: "exclamationmark.circle").foregroundStyle(Color.callEnd) }
        Button(isBusy ? "Отправляем…" : "Готово") { if let birthday { submit(birthday) } }.buttonStyle(BigButton()).disabled(birthday == nil || isBusy)
    }
}

private struct Waiting: View {
    @Environment(AppModel.self) private var model
    var body: some View {
        if let request = model.request {
            if request.isApproved == true { signingIn(request) } else { pending(request) }
            if let trouble = model.joinTrouble {
                Label(trouble + " Пробуем снова сами.", systemImage: "wifi.exclamationmark").foregroundStyle(Color.callEnd)
            }
            Button("Отменить заявку") { model.cancelRequest() }.buttonStyle(BigButton(quiet: true))
        }
    }

    @ViewBuilder private func signingIn(_ request: JoinRequest) -> some View {
        Text("\(request.displayName), входим").font(.largeTitle.bold())
        HStack(spacing: 12) {
            ProgressView()
            Text("Обычно это занимает несколько секунд.").font(.title3)
        }
    }

    @ViewBuilder private func pending(_ request: JoinRequest) -> some View {
        Text("\(request.displayName), вас сейчас впустят").font(.largeTitle.bold())
        Text("Назовите эти цифры тому, кто вас пригласил. У него на экране должны быть такие же.").font(.title3)
        Text(request.pairingCode)
            .font(.system(size: 60, weight: .bold, design: .rounded).monospacedDigit())
            .minimumScaleFactor(0.6).lineLimit(1)
            .frame(maxWidth: .infinity).padding(.vertical, 28).card()
            .accessibilityLabel(request.pairingCode.map(String.init).joined(separator: " "))
        HStack(spacing: 12) {
            ProgressView()
            Text("Ждём решения. Приложение можно закрыть и вернуться позже.").foregroundStyle(.secondary)
        }
    }
}

private struct Recovery: View {
    @Environment(AppModel.self) private var model
    @State private var key = ""
    @State private var error: String?
    @State private var isBusy = false

    var body: some View {
        Text("Подтвердите новый телефон").font(.largeTitle.bold())
        Text("Введите ключ восстановления. Он есть на старом телефоне: Настройки, «Ключ восстановления». Без него семья не сможет писать на этот телефон.").font(.title3)
        TextField("Ключ восстановления", text: $key, axis: .vertical)
            .textInputAutocapitalization(.never).autocorrectionDisabled()
            .font(.title3.monospaced()).padding(18).card()
        if let error { Label(error, systemImage: "exclamationmark.circle").foregroundStyle(Color.callEnd) }
        Button(isBusy ? "Проверяем…" : "Подтвердить") { submit() }
            .buttonStyle(BigButton()).disabled(key.isEmpty || isBusy)
            .onChange(of: model.recoveryKey, initial: true) { _, saved in
                // Ключ пришёл из Связки ключей iCloud: вводить его не нужно.
                if key.isEmpty, let saved { key = saved; submit() }
            }
    }

    private func submit() {
        guard !isBusy else { return }
        isBusy = true
        error = nil
        Task {
            do { try await model.restoreKeys(key) } catch {
                self.error = error.isConnectionProblem ? error.userText : "Ключ не подошёл. Проверьте каждый знак."
            }
            isBusy = false
        }
    }
}
