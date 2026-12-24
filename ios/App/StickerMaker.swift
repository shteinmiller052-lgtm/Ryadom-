import Accelerate
import libwebp
import UIKit

/// Превращает снимок в стикер: WebP 512×512 до 128 КБ, без метаданных. ImageIO писать WebP не умеет, поэтому кодирует libwebp.
enum StickerMaker {
    static let side = 512, limit = 128 << 10

    enum Problem: LocalizedError {
        case unreadable, tooComplex
        var errorDescription: String? {
            switch self {
            case .unreadable: "Не получилось прочитать картинку."
            case .tooComplex: "Картинка слишком сложная, выберите другую."
            }
        }
    }

    static func make(_ data: Data) throws -> Data {
        guard let image = UIImage.reduced(data, to: CGFloat(side))?.cgImage else { throw Problem.unreadable }
        return try make(image)
    }

    static func make(_ image: CGImage) throws -> Data {
        var pixels = try draw(image)
        for isRough in [false, true] {
            if isRough { // прозрачность сжимается без потерь и от качества не зависит, поэтому огрубляем её саму
                for at in stride(from: 3, to: pixels.count, by: 4) { pixels[at] = UInt8((Int(pixels[at]) + 8) / 17 * 17) }
            }
            for quality in [80, 70, 60, 50] as [Float] {
                if let ready = encode(pixels, quality), ready.count <= limit { return ready }
            }
        }
        throw Problem.tooComplex
    }

    /// Вписывает целиком, пустое место прозрачное. Цвета приводятся к sRGB.
    private static func draw(_ image: CGImage) throws -> [UInt8] {
        var pixels = [UInt8](repeating: 0, count: side * side * 4)
        let scale = min(CGFloat(side) / CGFloat(image.width), CGFloat(side) / CGFloat(image.height))
        let size = CGSize(width: CGFloat(image.width) * scale, height: CGFloat(image.height) * scale)
        let isDrawn = pixels.withUnsafeMutableBytes { bytes -> Bool in
            guard let space = CGColorSpace(name: CGColorSpace.sRGB),
                  let context = CGContext(data: bytes.baseAddress, width: side, height: side, bitsPerComponent: 8, bytesPerRow: side * 4, space: space,
                                          bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return false }
            context.interpolationQuality = .high
            context.draw(image, in: CGRect(origin: CGPoint(x: (CGFloat(side) - size.width) / 2, y: (CGFloat(side) - size.height) / 2), size: size))
            // WebP хранит цвет без умножения на прозрачность.
            var buffer = vImage_Buffer(data: bytes.baseAddress, height: vImagePixelCount(side), width: vImagePixelCount(side), rowBytes: side * 4)
            return vImageUnpremultiplyData_RGBA8888(&buffer, &buffer, vImage_Flags(kvImageNoFlags)) == kvImageNoError
        }
        guard isDrawn else { throw Problem.unreadable }
        return pixels
    }

    private static func encode(_ pixels: [UInt8], _ quality: Float) -> Data? {
        var output: UnsafeMutablePointer<UInt8>?
        let size = WebPEncodeRGBA(pixels, Int32(side), Int32(side), Int32(side * 4), quality, &output)
        guard size > 0, let output else { return nil }
        defer { WebPFree(output) }
        return Data(bytes: output, count: size)
    }
}
