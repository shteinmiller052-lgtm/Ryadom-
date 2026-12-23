import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

/// Код безопасности двух людей. У обоих на экранах он одинаковый; если нет, между ними кто-то подставил свой ключ.
/// Версия Android считает его так же, менять можно только вместе.
public enum SafetyCode {
    /// Восемь групп по пять цифр.
    public static func make(_ first: (user: String, key: String), _ second: (user: String, key: String)) -> [String] {
        let lines = ["\(first.user)\n\(first.key)", "\(second.user)\n\(second.key)"].sorted { Array($0.utf8).lexicographicallyPrecedes(Array($1.utf8)) }
        let digest = Array(SHA256.hash(data: Data("ryadom-safety\n\(lines[0])\n\(lines[1])".utf8)))
        return stride(from: 0, to: 32, by: 4).map { start in
            let number = digest[start ..< start + 4].reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
            return String(format: "%05d", number % 100_000)
        }
    }
}
