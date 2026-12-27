// Reading the full described soundtrack in short pieces, for playing it in time with the TV instead of
// only the describer's lines (App/SoundtrackPlayer.swift). Shared with the Mac tool (`adlab soundtrack`)
// so the pieces can be checked against the file.
//
// The TV's version may run at another speed (SpeedMatch.swift). The pieces are then resampled to keep
// up with it, which moves the pitch by the same 4 percent. Each piece starts exactly where the last one
// ended, to a fraction of a sample, so there is no seam between them.
import AVFoundation
import Foundation

final class SoundtrackReader {
    private let file: AVAudioFile
    var format: AVAudioFormat { file.processingFormat }
    var sampleRate: Double { file.processingFormat.sampleRate }
    var length: Double { Double(file.length) }           // frames

    init(_ url: URL) throws { file = try AVAudioFile(forReading: url) }

    /// `count` frames of sound to play, starting at soundtrack frame `frame` (may be fractional) and moving
    /// `rate` soundtrack frames per played frame. Shorter at the end of the file; nil when nothing is left.
    /// The next piece starts at `frame + frameLength * rate`.
    func piece(at frame: Double, count: Int, rate: Double) -> AVAudioPCMBuffer? {
        guard frame >= 0, rate > 0, frame < length - 4 else { return nil }
        let n = min(count, Int((length - 4 - frame) / rate) + 1)
        // One frame before and two after, for the curve through four points.
        let first = max(0, Int(frame) - 1), last = min(Int(length) - 1, Int(frame + Double(n) * rate) + 3)
        guard n > 0, let raw = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(last - first + 1)) else { return nil }
        file.framePosition = AVAudioFramePosition(first)
        // A read may return less than asked for, so read until it's all there.
        while Int(raw.frameLength) < last - first + 1 {
            guard let part = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: raw.frameCapacity - raw.frameLength),
                  (try? file.read(into: part, frameCount: part.frameCapacity)) != nil, part.frameLength > 0 else { break }
            for c in 0..<Int(format.channelCount) {
                (raw.floatChannelData![c] + Int(raw.frameLength)).update(from: part.floatChannelData![c], count: Int(part.frameLength))
            }
            raw.frameLength += part.frameLength
        }
        let have = Int(raw.frameLength)
        guard have > 4, let out = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(n)) else { return nil }
        let offset = frame - Double(first)
        var made = 0
        for c in 0..<Int(format.channelCount) {
            let x = raw.floatChannelData![c], y = out.floatChannelData![c]
            made = 0
            while made < n {
                let p = offset + Double(made) * rate, i = Int(p)
                guard i + 2 < have else { break }
                let t = Float(p - Double(i))
                if t == 0 { y[made] = x[i]; made += 1; continue }
                let a = i > 0 ? x[i - 1] : x[i], b = x[i], d = x[i + 1], e = x[i + 2]
                y[made] = b + 0.5 * t * (d - a + t * (2 * a - 5 * b + 4 * d - e + t * (3 * (b - d) + e - a)))
                made += 1
            }
        }
        out.frameLength = AVAudioFrameCount(made)
        return made > 0 ? out : nil
    }
}
