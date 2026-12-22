// swift-tools-version:6.0
import Foundation
import PackageDescription

// На Mac и в CI используется готовый XCFramework. Для проверки ядра на Linux
// переменная RYADOM_LINUX_SDK указывает на пакет с той же версией SDK,
// собранной под Linux (см. ios/tools/linux-sdk.sh).
let linuxSDK = ProcessInfo.processInfo.environment["RYADOM_LINUX_SDK"]
let matrix: Package.Dependency = linuxSDK.map { .package(name: "matrix-rust-components-swift", path: $0) }
    ?? .package(url: "https://github.com/element-hq/matrix-rust-components-swift", exact: "26.12.22")

var dependencies = [matrix]
var coreDependencies: [Target.Dependency] = []
var targets: [Target] = []
if linuxSDK != nil {
    dependencies.append(.package(url: "https://github.com/apple/swift-crypto", from: "3.0.0"))
    coreDependencies.append(.product(name: "Crypto", package: "swift-crypto"))
    targets.append(.executableTarget(name: "ryadom-e2e", dependencies: ["RyadomCore", "RyadomMatrix"], swiftSettings: [.swiftLanguageMode(.v5)]))
}

let package = Package(
    name: "RyadomKit",
    platforms: [.iOS(.v17)],
    products: [
        .library(name: "RyadomCore", targets: ["RyadomCore"]),
        .library(name: "RyadomMatrix", targets: ["RyadomMatrix"]),
    ],
    dependencies: dependencies,
    targets: targets + [
        .target(name: "RyadomCore", dependencies: coreDependencies, swiftSettings: [.swiftLanguageMode(.v5)]),
        .target(name: "RyadomMatrix",
                dependencies: ["RyadomCore", .product(name: "MatrixRustSDK", package: "matrix-rust-components-swift")],
                swiftSettings: [.swiftLanguageMode(.v5)]),
        .testTarget(name: "RyadomCoreTests", dependencies: ["RyadomCore"], swiftSettings: [.swiftLanguageMode(.v5)]),
    ]
)
