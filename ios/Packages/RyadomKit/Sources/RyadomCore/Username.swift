import Foundation

/// Короткое имя: от 4 до 32 знаков, латинские буквы, цифры и «_», первой идёт буква. То же правило проверяет сервер.
public enum Username {
    /// Приводит к общему виду, убирая «@» впереди. `nil`, если таким имя быть не может.
    public static func clean(_ text: String) -> String? {
        var name = text.trimmingCharacters(in: .whitespaces).lowercased()
        if name.hasPrefix("@") { name.removeFirst() }
        let letters = "a" ... "z" as ClosedRange<Character>
        guard (4 ... 32).contains(name.count), let first = name.first, letters.contains(first),
              name.allSatisfy({ $0.isASCII && ($0.isLowercase || $0.isNumber || $0 == "_") }) else { return nil }
        return name
    }
}
