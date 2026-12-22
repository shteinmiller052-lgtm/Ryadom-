#if os(Linux)
import MatrixRustSDK

/// Журнал SDK для отладки сквозного теста. В приложение iOS не попадает.
public func enableSDKLog() throws {
    try initPlatform(config: .init(logLevel: .warn, traceLogPacks: [], extraTargets: [], writeToStdoutOrSystem: true, writeToFiles: nil, sentryConfig: nil),
                     useLightweightTokioRuntime: false)
}
#endif
