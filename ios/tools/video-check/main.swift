import AVFoundation

// Проверка сжатия на Mac: шумный ролик 1920×1080, 60 кадров, 10 секунд, со звуком и поворотом.
let folder = FileManager.default.temporaryDirectory
let source = folder.appendingPathComponent("source.mov"), result = folder.appendingPathComponent("result.mp4")
for file in [source, result] { try? FileManager.default.removeItem(at: file) }
func size(_ file: URL) -> Double { Double((try? file.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0) / 1_048_576 }

let writer = try AVAssetWriter(outputURL: source, fileType: .mov)
let video = AVAssetWriterInput(mediaType: .video, outputSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 1920, AVVideoHeightKey: 1080,
                                                                    AVVideoCompressionPropertiesKey: [AVVideoAverageBitRateKey: 20_000_000]])
video.transform = CGAffineTransform(rotationAngle: .pi / 2)
let audio = AVAssetWriterInput(mediaType: .audio, outputSettings: [AVFormatIDKey: kAudioFormatMPEG4AAC, AVNumberOfChannelsKey: 1, AVSampleRateKey: 44100, AVEncoderBitRateKey: 64000])
let adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: video, sourcePixelBufferAttributes: [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA, kCVPixelBufferWidthKey as String: 1920, kCVPixelBufferHeightKey as String: 1080])
writer.add(video); writer.add(audio)
writer.startWriting(); writer.startSession(atSourceTime: .zero)

var asbd = AudioStreamBasicDescription(mSampleRate: 44100, mFormatID: kAudioFormatLinearPCM, mFormatFlags: kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked,
                                       mBytesPerPacket: 2, mFramesPerPacket: 1, mBytesPerFrame: 2, mChannelsPerFrame: 1, mBitsPerChannel: 16, mReserved: 0)
var format: CMAudioFormatDescription?
CMAudioFormatDescriptionCreate(allocator: nil, asbd: &asbd, layoutSize: 0, layout: nil, magicCookieSize: 0, magicCookie: nil, extensions: nil, formatDescriptionOut: &format)
func tone(_ second: Int) -> CMSampleBuffer {
    var block: CMBlockBuffer?, sample: CMSampleBuffer?
    let step: Double = 440 * 2 * Double.pi / 44100
    let data: [Int16] = (0 ..< 44100).map { (index: Int) -> Int16 in Int16(8000 * sin(Double(index) * step)) }
    CMBlockBufferCreateWithMemoryBlock(allocator: nil, memoryBlock: nil, blockLength: 88200, blockAllocator: nil, customBlockSource: nil, offsetToData: 0, dataLength: 88200, flags: kCMBlockBufferAssureMemoryNowFlag, blockBufferOut: &block)
    data.withUnsafeBytes { _ = CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block!, offsetIntoDestination: 0, dataLength: 88200) }
    CMAudioSampleBufferCreateReadyWithPacketDescriptions(allocator: nil, dataBuffer: block!, formatDescription: format!, sampleCount: 44100, presentationTimeStamp: CMTime(value: CMTimeValue(second), timescale: 1), packetDescriptions: nil, sampleBufferOut: &sample)
    return sample!
}
for frame in 0 ..< 600 {
    while !video.isReadyForMoreMediaData { usleep(2000) }
    var buffer: CVPixelBuffer?
    CVPixelBufferPoolCreatePixelBuffer(nil, adaptor.pixelBufferPool!, &buffer)
    CVPixelBufferLockBaseAddress(buffer!, [])
    let base = CVPixelBufferGetBaseAddress(buffer!)!.assumingMemoryBound(to: UInt32.self), row = CVPixelBufferGetBytesPerRow(buffer!) / 4
    for y in 0 ..< 1080 {
        let line = base + y * row, noise = UInt32.random(in: 0 ..< 60)
        let green = UInt32((y + frame * 3) & 255) << 8
        for x in 0 ..< 1920 {
            let red = UInt32((x + frame * 7) & 255) << 16, blue = (UInt32(x ^ y) & 127) + noise
            line[x] = 0xFF00_0000 | red | green | blue
        }
    }
    CVPixelBufferUnlockBaseAddress(buffer!, [])
    adaptor.append(buffer!, withPresentationTime: CMTime(value: CMTimeValue(frame), timescale: 60))
    if frame % 60 == 0 { while !audio.isReadyForMoreMediaData { usleep(2000) }; audio.append(tone(frame / 60)) }
}
video.markAsFinished(); audio.markAsFinished()
await writer.finishWriting()
guard writer.status == .completed else { print("исходник не собрался: \(String(describing: writer.error))"); exit(2) }

let began = Date()
try await VideoSqueeze.run(AVURLAsset(url: source), to: result)
let ready = AVURLAsset(url: result), track = try await ready.loadTracks(withMediaType: .video)[0], sounds = try await ready.loadTracks(withMediaType: .audio).count
let (length, shape, rate) = try await (ready.load(.duration).seconds, track.load(.naturalSize), track.load(.nominalFrameRate))
print(String(format: "было %.1f МБ, стало %.2f МБ, %.1f с, %.0f×%.0f, %.0f кадров, звук: %d, сжатие заняло %.1f с", size(source), size(result), length, shape.width, shape.height, rate, sounds, -began.timeIntervalSinceNow))
let isGood = size(result) < 4.2 && abs(length - 10) < 0.3 && shape == CGSize(width: 720, height: 1280) && abs(rate - 30) < 1.5 && sounds == 1
print(isGood ? "СЖАТИЕ ВЕРНО" : "СЖАТИЕ НЕВЕРНО")
exit(isGood ? 0 : 1)
