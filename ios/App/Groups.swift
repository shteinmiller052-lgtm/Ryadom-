import RyadomCore
import RyadomMatrix
import SwiftUI

// Группы: создание, участники, права. Сообщения в них зашифрованы так же, как в личных чатах.

extension Int {
    /// 1 участник, 2 участника, 5 участников.
    var people: String {
        let tens = self % 100, ones = self % 10
        if ones == 1, tens != 11 { return "\(self) участник" }
        return (2 ... 4).contains(ones) && !(12 ... 14).contains(tens) ? "\(self) участника" : "\(self) участников"
    }
}

extension AppModel {
    /// Ошибки групп с именем человека вместо номера.
    func explain(_ error: Error) -> String {
        switch error {
        case let MatrixError.memberNotReady(user): "\(name(of: user)) ещё завершает вход. Попробуйте добавить через минуту."
        case let MatrixError.memberChangedKey(user): "\(name(of: user)): изменился ключ безопасности. Откройте личный чат и подтвердите, что это точно этот человек."
        default: error.userText
        }
    }

    func text(_ event: GroupEvent, by sender: String) -> String {
        let who = sender == me?.userId ? "Вы" : name(of: sender)
        return switch event {
        case .created: "\(who): группа создана"
        case let .added(user): user == me?.userId ? "Вы теперь в группе" : "\(name(of: user)) теперь в группе"
        case let .removed(user): "\(name(of: user)) больше не в группе"
        case .left: "\(name(of: sender)) больше не в группе"
        case let .renamed(name): "\(who): новое имя «\(name)»"
        case let .photo(isSet): isSet ? "\(who): новое фото" : "\(who): фото убрано"
        case let .admin(user, isOn): isOn ? "\(who): \(name(of: user)) теперь администратор" : "\(who): \(name(of: user)) больше не администратор"
        }
    }

    /// - Returns: `nil`, если группа создана и открыта, иначе объяснение.
    func createGroup(_ name: String, _ people: [String], photo: UIImage?) async -> String? {
        do {
            let (id, missing) = try await connect().0.createGroup(name: name, people: people, photo: photo?.jpegData(compressionQuality: 0.85))
            if let photo { PhotoStore.shared.setOwn(photo, for: id) }
            tab = .chats
            chatPath = [id]
            if !missing.isEmpty {
                alert = "Группа создана, но сервер пока не добавил: \(missing.map(self.name(of:)).joined(separator: ", ")). Добавьте их через несколько минут в сведениях о группе."
            }
            return nil
        } catch { return explain(error) }
    }
}

/// Строка человека с отметкой выбора.
private struct PickRow: View {
    let member: Member
    let isOn: Bool
    let tap: () -> Void

    var body: some View {
        Button(action: tap) {
            HStack(spacing: 12) {
                Avatar(name: member.displayName, id: member.userId, size: 42)
                Text(member.displayName).font(.callout.weight(.semibold)).foregroundStyle(Color.ink)
                Spacer(minLength: 6)
                Image(systemName: isOn ? "checkmark.circle.fill" : "circle").font(.title3).foregroundStyle(isOn ? Color.accent : .dim.opacity(0.6))
            }
            .padding(.vertical, 8)
        }
        .buttonStyle(RowButton()).plainRow()
        .accessibilityAddTraits(isOn ? .isSelected : [])
    }
}

private func sorted(_ people: [Member], _ search: String) -> [Member] {
    people.filter { search.isEmpty || $0.displayName.localizedCaseInsensitiveContains(search) }
        .sorted { $0.displayName.localizedStandardCompare($1.displayName) == .orderedAscending }
}

struct NewGroupScreen: View {
    @Environment(AppModel.self) private var model
    /// Закрывает весь лист, а не только этот экран.
    let close: () -> Void
    @State private var name = ""
    @State private var chosen: Set<String> = []
    @State private var photo: UIImage?
    @State private var isPicking = false
    @State private var isBusy = false
    @State private var problem: String?

    private var canCreate: Bool { !isBusy && !chosen.isEmpty && !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var body: some View {
        List {
            HStack(spacing: 14) {
                Button { isPicking = true } label: {
                    ZStack {
                        if let photo { Image(uiImage: photo).resizable().scaledToFill() } else {
                            Color.highlight
                            Image(systemName: "camera").font(.system(size: 22)).foregroundStyle(Color.link)
                        }
                    }
                    .frame(width: 60, height: 60).clipShape(Circle())
                }
                .buttonStyle(PressButton()).accessibilityLabel("Фото группы")
                TextField("Имя группы", text: $name).font(.body).textInputAutocapitalization(.sentences).padding(14).card()
            }
            .padding(.horizontal, 8).padding(.vertical, 10).plainRow()
            Text("Сообщения в группе прочитают только её участники. Имя, фото и состав группы хранятся на вашем сервере открыто.")
                .font(.footnote).foregroundStyle(Color.dim).padding(.horizontal, 10).plainRow()
            SectionTitle(chosen.isEmpty ? "Кого добавить" : "Выбрано: \(chosen.count)").padding(.horizontal, 10).padding(.top, 14).padding(.bottom, 4).plainRow()
            ForEach(sorted(model.contacts, "")) { member in
                PickRow(member: member, isOn: chosen.contains(member.userId)) { chosen.formSymmetricDifference([member.userId]) }
            }
        }
        .listStyle(.plain).clearList()
        .environment(\.defaultMinListRowHeight, 0)
        .scrollDismissesKeyboard(.immediately)
        .safeAreaInset(edge: .bottom) {
            Button(isBusy ? "Создаём…" : "Создать группу", action: create).buttonStyle(BigButton()).disabled(!canCreate)
                .padding(.horizontal, 20).padding(.vertical, 10).background(Color.canvas)
        }
        .navigationTitle("Новая группа").navigationBarTitleDisplayMode(.inline)
        .photoPicker(isPresented: $isPicking) { photo = $0 }
        .alert("Группа не создана", isPresented: Binding(get: { problem != nil }, set: { if !$0 { problem = nil } })) { Button("Понятно") {} } message: { Text(problem ?? "") }
        .interactiveDismissDisabled(isBusy)
    }

    private func create() {
        isBusy = true
        Task {
            problem = await model.createGroup(name, Array(chosen), photo: photo)
            isBusy = false
            if problem == nil { close() }
        }
    }
}

private struct AddPeopleSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let present: Set<String>
    let add: ([String]) -> Void
    @State private var chosen: Set<String> = []
    @State private var search = ""

    var body: some View {
        let others = model.contacts.filter { !present.contains($0.userId) }
        NavigationStack {
            List(sorted(others, search)) { member in
                PickRow(member: member, isOn: chosen.contains(member.userId)) { chosen.formSymmetricDifference([member.userId]) }
            }
            .listStyle(.plain).clearList()
            .overlay { if others.isEmpty { ContentUnavailableView("Все контакты уже здесь", systemImage: "person.2") } }
            .searchable(text: $search, placement: .navigationBarDrawer(displayMode: .always), prompt: "Найти контакт")
            .navigationTitle("Добавить в группу").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) { Button("Добавить") { add(Array(chosen)); dismiss() }.disabled(chosen.isEmpty) }
            }
        }
    }
}

/// Сведения о группе.
struct GroupScreen: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let roomID: String
    @State private var group: GroupInfo?
    @State private var problem: String?
    @State private var isBusy = false
    @State private var isPicking = false
    @State private var isRenaming = false
    @State private var isAdding = false
    @State private var isLeaving = false
    @State private var name = ""
    @State private var selected: GroupInfo.Person?

    private var people: [GroupInfo.Person] {
        (group?.people ?? []).sorted { a, b in
            a.isAdmin != b.isAdmin ? a.isAdmin : model.name(of: a.id).localizedStandardCompare(model.name(of: b.id)) == .orderedAscending
        }
    }

    var body: some View {
        ScrollView {
            if let group {
                VStack(spacing: 6) {
                    Avatar(name: group.name, id: roomID, size: 120).overlay { if isBusy { ProgressView().tint(.white) } }
                    Text(group.name).font(.title2.bold()).foregroundStyle(Color.ink).multilineTextAlignment(.center)
                    Text(group.people.count.people).font(.subheadline).foregroundStyle(Color.dim)
                }
                .padding(.vertical, 22).padding(.horizontal, 20)
                VStack(spacing: 0) {
                    if group.canManage {
                        Button { isAdding = true } label: { InfoRow(icon: "person.badge.plus", title: "Добавить людей") }
                        Button { name = group.name; isRenaming = true } label: { InfoRow(icon: "pencil", title: "Изменить имя") }
                        let hasPhoto = PhotoStore.shared.image(of: roomID) != nil
                        Button { isPicking = true } label: { InfoRow(icon: "camera", title: hasPhoto ? "Заменить фото" : "Выбрать фото") }
                        if hasPhoto { Button { setPhoto(nil) } label: { InfoRow(icon: "trash", title: "Убрать фото", tint: .danger) } }
                    }
                    ChatContentRows(rooms: [roomID])
                    SectionTitle("Участники").padding(.top, 16).padding(.bottom, 4)
                    ForEach(people) { row($0) }
                    Button { isLeaving = true } label: { InfoRow(icon: "rectangle.portrait.and.arrow.right", title: "Выйти из группы", tint: .danger) }.padding(.top, 12)
                }
                .buttonStyle(.plain).disabled(isBusy)
                .padding(.horizontal, 20)
                Text("Новые участники видят только то, что написано после их добавления. Имя, фото и состав группы хранятся на вашем сервере открыто, сообщения зашифрованы.")
                    .font(.footnote).foregroundStyle(Color.dim).padding(20)
            } else { ProgressView().padding(60) }
        }
        .background(Backdrop())
        .navigationTitle("Группа").navigationBarTitleDisplayMode(.inline)
        .task {
            PhotoStore.shared.recheck(roomID)
            while !Task.isCancelled { // состав могут менять и другие администраторы
                await load()
                try? await Task.sleep(for: .seconds(5))
            }
        }
        .photoPicker(isPresented: $isPicking) { setPhoto($0) }
        .sheet(isPresented: $isAdding) { AddPeopleSheet(present: Set(people.map(\.id))) { new in run { try await $0.add(new, to: roomID) } } }
        .alert("Имя группы", isPresented: $isRenaming) {
            TextField("Имя группы", text: $name)
            Button("Отмена", role: .cancel) {}
            Button("Сохранить") { let new = name; run { try await $0.renameGroup(roomID, to: new) } }.disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        }
        .confirmationDialog(selected.map { model.name(of: $0.id) } ?? "", isPresented: Binding(get: { selected != nil }, set: { if !$0 { selected = nil } }), titleVisibility: .visible, presenting: selected) { actions($0) }
        .confirmationDialog("Выйти из группы?", isPresented: $isLeaving, titleVisibility: .visible) {
            Button("Выйти", role: .destructive) {
                run(reload: false) { try await $0.leaveGroup(roomID) } done: {
                    dismiss()
                    model.chatPath = []
                }
            }
        } message: { Text("Вернуться можно, если администратор группы добавит вас снова.") }
        .alert("Рядом", isPresented: Binding(get: { problem != nil }, set: { if !$0 { problem = nil } })) { Button("Понятно") {} } message: { Text(problem ?? "") }
    }

    private func row(_ person: GroupInfo.Person) -> some View {
        Button { if person.id != model.me?.userId { selected = person } } label: {
            HStack(spacing: 12) {
                Avatar(name: model.name(of: person.id), id: person.id, size: 42)
                VStack(alignment: .leading, spacing: 1) {
                    Text(person.id == model.me?.userId ? "\(model.name(of: person.id)) (вы)" : model.name(of: person.id)).font(.callout.weight(.semibold)).foregroundStyle(Color.ink)
                    if person.isWaiting { Text("появится, когда откроет приложение").font(.footnote).foregroundStyle(Color.dim) } else if person.isAdmin {
                        Text("администратор").font(.footnote).foregroundStyle(Color.link)
                    }
                }
                Spacer(minLength: 0)
            }
            .padding(.vertical, 7).contentShape(Rectangle())
        }
    }

    @ViewBuilder private func actions(_ person: GroupInfo.Person) -> some View {
        if let member = model.person(person.id) {
            Button("Написать лично") {
                dismiss()
                Task { await model.openChat(with: member) }
            }
        }
        if group?.canManage == true {
            if !person.isAdmin, !person.isWaiting { Button("Сделать администратором") { run { try await $0.setAdmin(person.id, true, in: roomID) } } }
            if person.isBelowMe {
                if person.isAdmin { Button("Забрать права администратора") { run { try await $0.setAdmin(person.id, false, in: roomID) } } }
                Button("Удалить из группы", role: .destructive) { run { try await $0.remove(person.id, from: roomID) } }
            }
        }
    }

    private func load() async {
        #if DEBUG
        if Demo.isOn { group = Demo.group; return }
        #endif
        do { group = try await model.connect().0.groupInfo(roomID) } catch { if group == nil, !Task.isCancelled { problem = error.userText } }
    }

    private func setPhoto(_ photo: UIImage?) {
        run { try await $0.setGroupPhoto(roomID, photo?.jpegData(compressionQuality: 0.85)) } done: { PhotoStore.shared.setOwn(photo, for: roomID) }
    }

    private func run(reload: Bool = true, _ work: @escaping (MatrixSession) async throws -> Void, done: @escaping () -> Void = {}) {
        isBusy = true
        Task {
            do {
                try await work(try await model.connect().0)
                done()
            } catch { problem = model.explain(error) }
            if reload { await load() }
            isBusy = false
        }
    }
}
