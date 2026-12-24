import RyadomCore
import SwiftUI

/// Вход: ссылка → код → сверка цифр → администратор впускает.
struct JoinFlow: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 28) {
                Wordmark(size: 30).padding(.top, 28)
                switch model.stage {
                case .waiting: Waiting()
                case .rejected:
                    Text("Войти не получилось").font(.title.bold())
                    Text("Заявку отклонили, или приглашение устарело. Попросите прислать новое.").font(.body)
                    Button("Ввести другое приглашение") { model.restart() }.buttonStyle(BigButton())
                case .revoked:
                    Text("Доступ этого телефона отозван").font(.title.bold())
                    Text("Переписка с него удалена. Если это ошибка, позвоните администратору и попросите новое приглашение.").font(.body)
                    Button("Понятно") { model.restart() }.buttonStyle(BigButton())
                case .needsRecovery: Recovery()
                default:
                    if let invite = model.invite { EnterCode(invite: invite) } else { PasteLink() }
                }
            }
            .foregroundStyle(Color.ink)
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
        Text("Чат только для своих").font(.title.bold())
        Text("Сюда попадают по личному приглашению. Откройте ссылку, которую вам прислали, или вставьте её здесь.").font(.body)
        TextField("Ссылка-приглашение", text: $text, axis: .vertical)
            .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
            .font(.body).padding(16).card()
        if isWrong { Label("В этом тексте нет приглашения. Скопируйте ссылку целиком.", systemImage: "exclamationmark.circle").foregroundStyle(Color.danger) }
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
        .buttonBorderShape(.roundedRectangle(radius: 16)).controlSize(.large).tint(Color.deep)
    }
}

private struct EnterCode: View {
    @Environment(AppModel.self) private var model
    let invite: InviteLink
    @State private var code = ""
    @State private var error: String?
    @State private var isBusy = false
    @State private var step = Step.code
    @State private var name = ""
    @FocusState private var focused: Bool
    private enum Step { case code, name, birthday }

    var body: some View {
        switch step {
        case .code: codeForm
        case .name: EnterName(name: $name, isBusy: isBusy, error: error) { submit() }
        case .birthday: EnterBirthday(isBusy: isBusy, error: error) { submit($0) }
        }
    }

    @ViewBuilder private var codeForm: some View {
        Text("Код из шести цифр").font(.title.bold())
        Text("Его называет тот, кто вас пригласил. Лучше всего по телефону.").font(.body)
        TextField("000000", text: $code)
            .keyboardType(.numberPad).textContentType(.oneTimeCode).focused($focused)
            .font(.system(size: 44, weight: .bold).monospacedDigit())
            .multilineTextAlignment(.center).padding(.vertical, 16).card()
            .onChange(of: code) { _, new in
                code = String(new.filter { $0.isASCII && $0.isNumber }.prefix(6))
                if code.count == 6 { submit() }
            }
            .onAppear { focused = true }
        if let error { Label(error, systemImage: "exclamationmark.circle").foregroundStyle(Color.danger) }
        Button(isBusy ? "Проверяем…" : "Продолжить", action: { submit() }).buttonStyle(BigButton()).disabled(code.count != 6 || isBusy)
        Button("Другое приглашение") { model.invite = nil }.frame(maxWidth: .infinity).font(.headline)
            .sensoryFeedback(.error, trigger: error) { $1 != nil }
    }

    private func submit(_ birthday: Birthday? = nil) {
        guard !isBusy, code.count == 6 else { return }
        isBusy = true
        error = nil
        Task {
            do { try await model.submit(invite, code: code, name: name, birthday: birthday) } catch let error as GateError {
                // Пока сервер о чём-то спрашивает, код подошёл, а приглашение ещё не израсходовано.
                switch error.code {
                case "name_required": withAnimation(.smooth) { step = .name }
                case "birthday_required": withAnimation(.smooth) { step = .birthday }
                case "name_taken":
                    withAnimation(.smooth) { step = .name }
                    self.error = error.userText
                default:
                    self.error = error.userText
                    if step == .code { code = "" }
                }
            } catch {
                self.error = error.userText
                if step == .code { code = "" }
            }
            isBusy = false
        }
    }
}

private struct EnterName: View {
    @Binding var name: String
    let isBusy: Bool
    let error: String?
    let submit: () -> Void
    @FocusState private var focused: Bool
    private var isEmpty: Bool { name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var body: some View {
        Text("Как вас называть?").font(.title.bold())
        Text("Имя или прозвище, под которым вас увидят остальные. Потом его можно сменить.").font(.body)
        TextField("Например, Нина", text: $name)
            .textInputAutocapitalization(.words).textContentType(.nickname).submitLabel(.continue).focused($focused)
            .font(.title3).padding(16).card()
            .onChange(of: name) { _, new in if new.count > 40 { name = String(new.prefix(40)) } }
            .onSubmit { if !isEmpty { submit() } }
            .onAppear { focused = true }
        if let error { Label(error, systemImage: "exclamationmark.circle").foregroundStyle(Color.danger) }
        Button(isBusy ? "Проверяем…" : "Продолжить", action: submit).buttonStyle(BigButton()).disabled(isEmpty || isBusy)
    }
}

/// Для тех, кто вошёл со старым приложением и остался без имени.
struct NameScreen: View {
    @Environment(AppModel.self) private var model
    @State private var name = ""
    @State private var error: String?
    @State private var isBusy = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                EnterName(name: $name, isBusy: isBusy, error: error) {
                    isBusy = true
                    Task {
                        error = await model.takeName(name)
                        isBusy = false
                    }
                }
                Button("Не сейчас") { model.isNameLater = true }.buttonStyle(BigButton(quiet: true))
            }
            .foregroundStyle(Color.ink)
            .padding(24).padding(.top, 40)
            .frame(maxWidth: 560).frame(maxWidth: .infinity)
        }
        .background(Backdrop())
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
        Text("Когда вас поздравлять?").font(.title.bold())
        Text("День рождения увидят только ваши контакты. Год можно не указывать.").font(.body)
        HStack(spacing: 0) {
            Picker("День", selection: $day) { ForEach(1 ... 31, id: \.self) { Text("\($0)") } }
            Picker("Месяц", selection: $month) { ForEach(1 ... 12, id: \.self) { Text(Self.months[$0 - 1]) } }
        }
        .pickerStyle(.wheel).font(.body).frame(height: 170).card()
        TextField("Год, если хотите", text: $year).keyboardType(.numberPad).font(.body).padding(16).card()
        if birthday == nil { Text("Такой даты нет в календаре.").foregroundStyle(Color.danger) }
        if let error { Label(error, systemImage: "exclamationmark.circle").foregroundStyle(Color.danger) }
        Button(isBusy ? "Отправляем…" : "Готово") { if let birthday { submit(birthday) } }.buttonStyle(BigButton()).disabled(birthday == nil || isBusy)
    }
}

private struct Waiting: View {
    @Environment(AppModel.self) private var model
    var body: some View {
        if let request = model.request {
            if request.isApproved == true { signingIn(request) } else { pending(request) }
            if let trouble = model.joinTrouble {
                Label(trouble + " Пробуем снова сами.", systemImage: "wifi.exclamationmark").foregroundStyle(Color.danger)
            }
            Button("Отменить заявку") { model.cancelRequest() }.buttonStyle(BigButton(quiet: true))
        }
    }

    @ViewBuilder private func signingIn(_ request: JoinRequest) -> some View {
        Text("\(request.displayName), входим").font(.title.bold())
        HStack(spacing: 12) {
            ProgressView()
            Text("Обычно это занимает несколько секунд.").font(.body)
        }
    }

    @ViewBuilder private func pending(_ request: JoinRequest) -> some View {
        Text("\(request.displayName), вас сейчас впустят").font(.title.bold())
        Text("Назовите эти цифры тому, кто вас пригласил. У него на экране должны быть такие же.").font(.body)
        Text(request.pairingCode)
            .font(.system(size: 60, weight: .bold).monospacedDigit())
            .minimumScaleFactor(0.6).lineLimit(1)
            .frame(maxWidth: .infinity).padding(.vertical, 28).card()
            .accessibilityLabel(request.pairingCode.map(String.init).joined(separator: " "))
        HStack(spacing: 12) {
            ProgressView()
            Text("Ждём решения. Приложение можно закрыть и вернуться позже.").foregroundStyle(Color.dim)
        }
    }
}

private struct Recovery: View {
    @Environment(AppModel.self) private var model
    @State private var key = ""
    @State private var error: String?
    @State private var isBusy = false

    var body: some View {
        Text("Подтвердите новый телефон").font(.title.bold())
        Text("Введите ключ восстановления. Он есть на старом телефоне: Настройки, «Ключ восстановления». Без него вам не смогут писать на этот телефон.").font(.body)
        TextField("Ключ восстановления", text: $key, axis: .vertical)
            .textInputAutocapitalization(.never).autocorrectionDisabled()
            .font(.body.monospaced()).padding(16).card()
        if let error { Label(error, systemImage: "exclamationmark.circle").foregroundStyle(Color.danger) }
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
