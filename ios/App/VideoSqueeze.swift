@preconcurrency import AVFoundation

/// Сжимает ролик для отправки: длинная сторона до 1280, до 30 кадров в секунду, около 2,5 Мбит/с.
/// Полминуты занимают примерно 10 МБ. Место и время съёмки в новый файл не попадают. На Android числа те же.
enum VideoSqueeze {
    static let side: CGFloat = 1280, bitrate = 2_500_000, frames: Int32 = 30
    struct Failure: Error {}

    static func run(_ asset: AVURLAsset, to file: URL) async throws {
        guard let track = try await asset.loadTracks(withMediaType: .video).first else { throw Failure() }
        let sound = try await asset.loadTracks(withMediaType: .audio).first
        let (length, rate, weight) = try await (asset.load(.duration), track.load(.nominalFrameRate), track.load(.estimatedDataRate))

        // Композиция сама поворачивает кадр, прореживает 60 кадров до 30 и переводит HDR в обычный цвет.
        let composition = try await AVMutableVideoComposition.videoComposition(withPropertiesOf: asset)
        composition.sourceTrackIDForFrameTiming = kCMPersistentTrackID_Invalid // иначе кадры идут в темпе исходника, а не нашем
        composition.frameDuration = CMTime(value: 1, timescale: CMTimeScale(min(frames, max(1, Int32(rate.rounded())))))
        composition.colorPrimaries = AVVideoColorPrimaries_ITU_R_709_2
        composition.colorTransferFunction = AVVideoTransferFunction_ITU_R_709_2
        composition.colorYCbCrMatrix = AVVideoYCbCrMatrix_ITU_R_709_2
        let full = composition.renderSize, scale = min(1, side / max(full.width, full.height, 1))
        guard full.width > 1, full.height > 1 else { throw Failure() }
        func even(_ value: CGFloat) -> Int { max(2, Int((value * scale / 2).rounded()) * 2) }

        let reader = try AVAssetReader(asset: asset), writer = try AVAssetWriter(outputURL: file, fileType: .mp4)
        reader.timeRange = CMTimeRange(start: .zero, duration: length)
        writer.shouldOptimizeForNetworkUse = true

        let frames = AVAssetReaderVideoCompositionOutput(videoTracks: [track], videoSettings: [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange])
        frames.videoComposition = composition
        frames.alwaysCopiesSampleData = false
        let picture = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: even(full.width), AVVideoHeightKey: even(full.height), AVVideoScalingModeKey: AVVideoScalingModeResize,
            AVVideoCompressionPropertiesKey: [
                // Лёгкий ролик тяжелее не делаем.
                AVVideoAverageBitRateKey: weight > 0 ? min(bitrate, max(300_000, Int(weight))) : bitrate,
                AVVideoMaxKeyFrameIntervalDurationKey: 2, AVVideoProfileLevelKey: AVVideoProfileLevelH264HighAutoLevel,
            ] as [String: Any],
        ])
        var pairs: [(AVAssetReaderOutput, AVAssetWriterInput)] = [(frames, picture)]
        if let sound {
            pairs.append((AVAssetReaderTrackOutput(track: sound, outputSettings: [AVFormatIDKey: kAudioFormatLinearPCM]),
                          AVAssetWriterInput(mediaType: .audio, outputSettings: [AVFormatIDKey: kAudioFormatMPEG4AAC, AVNumberOfChannelsKey: 2, AVSampleRateKey: 44100, AVEncoderBitRateKey: 128_000])))
        }
        for (output, input) in pairs {
            input.expectsMediaDataInRealTime = false
            guard reader.canAdd(output), writer.canAdd(input) else { throw Failure() }
            reader.add(output)
            writer.add(input)
        }
        guard writer.startWriting(), reader.startReading() else { throw writer.error ?? reader.error ?? Failure() }
        writer.startSession(atSourceTime: .zero)
        await withTaskGroup(of: Void.self) { group in
            for (index, pair) in pairs.enumerated() { let pump = Pump(output: pair.0, input: pair.1); group.addTask { await pump.run(index) } }
        }
        guard reader.status == .completed else { writer.cancelWriting(); throw reader.error ?? Failure() }
        await writer.finishWriting()
        guard writer.status == .completed else { throw writer.error ?? Failure() }
    }

    /// Перекладывает кадры или звук, пока они не кончатся.
    private struct Pump: @unchecked Sendable {
        let output: AVAssetReaderOutput
        let input: AVAssetWriterInput

        func run(_ index: Int) async {
            let queue = DispatchQueue(label: "ryadom.video.\(index)")
            await withCheckedContinuation { (done: CheckedContinuation<Void, Never>) in
                nonisolated(unsafe) var isOver = false
                input.requestMediaDataWhenReady(on: queue) {
                    while !isOver, input.isReadyForMoreMediaData {
                        if let sample = output.copyNextSampleBuffer(), input.append(sample) { continue }
                        isOver = true
                        input.markAsFinished()
                        done.resume()
                    }
                }
            }
        }
    }
}
