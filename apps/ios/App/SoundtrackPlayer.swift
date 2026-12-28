// Plays the whole described soundtrack (programme and describer together) in time with the TV, for
// viewers who'd rather hear that than the describer's lines alone. Nothing has to be found or cut out
// first, so a title is ready as soon as it has fingerprints. Driven like NarrationPlayer.
import AVFoundation
import Foundation

/// What the Watch tab needs from whatever is playing along with the TV.
@MainActor
protocol SyncedPlayer: AnyObject {
    var adjustment: Double { get set }
    var rate: Double { get set }
    var clipCount: Int { get }
    var nowPlaying: String? { get }
    func start()
    func restart()
    func stop()
    func detach()
    func update(episode: String?, ref: Double?, wall: Double, confident: Bool)
}

@MainActor
final class SoundtrackPlayer: SyncedPlayer {
    private let engine: AVAudioEngine
    private let node = AVAudioPlayerNode()
    private var readers: [String: SoundtrackReader] = [:]
    var adjustment: Double = 0
    var rate: Double = 1
    let clipCount = 0
    var onPlay: ((NarrationClip, Double) -> Void)?

    /// What's playing: soundtrack time `ref` is heard at wall time `wall`, moving at `rate`.
    private var timeline: (episode: String, ref: Double, wall: Double, rate: Double, adjustment: Double)?
    private var nextFrame = 0.0       // soundtrack frame the next piece starts at
    private var offSince: Double?     // when the playing sound was first found to be a little out

    static let piece = 2.0, ahead = 5.0
    /// Out by more than `jump` s: move at once. By more than `drift` s for `patience` s: move then. Less isn't
    /// worth a break in the sound.
    static let jump = 0.3, drift = 0.06, patience = 1.0

    init(engine: AVAudioEngine, episodeFiles: [URL]) {
        self.engine = engine
        for url in episodeFiles { readers[url.deletingPathExtension().lastPathComponent] = try? SoundtrackReader(url) }
        engine.attach(node)
        // One node, one format: leave out any episode in another format rather than fail when it's played.
        if let fmt = readers.sorted(by: { $0.key < $1.key }).first?.value.format {
            readers = readers.filter { $0.value.format == fmt }
            engine.connect(node, to: engine.mainMixerNode, format: fmt)
        }
    }

    var nowPlaying: String? { timeline.map { "\($0.episode) soundtrack" } }
    func start() { if !node.isPlaying { node.play() } }
    func restart() { timeline = nil; offSince = nil; node.stop(); node.play() }
    func detach() { timeline = nil; node.stop(); engine.detach(node) }
    func stop() {
        guard timeline != nil else { return }
        timeline = nil; offSince = nil
        node.stop()
        if engine.isRunning { node.play() }
    }

    func update(episode ep: String?, ref: Double?, wall: Double, confident: Bool) {
        guard let ep, let ref, let reader = readers[ep] else { stop(); return }
        let now = Date().timeIntervalSince1970
        let refNow = ref + (now - wall) * rate
        if let t = timeline {
            let off = abs(refNow - (t.ref + (now - t.wall) * t.rate))
            let ranOut = (nextFrame / reader.sampleRate - t.ref) / t.rate < now - t.wall
            if t.episode != ep || t.rate != rate || t.adjustment != adjustment || (confident && off > Self.jump) {
                stop()
            } else if ranOut {
                stop()      // held up for seconds: more sound added now would be late from here on, so start again
            } else if confident && off > Self.drift {
                if offSince == nil { offSince = now }
                if now - offSince! > Self.patience { stop() }
            } else if confident {
                offSince = nil
            }
        }
        if timeline == nil {
            guard confident else { return }
            begin(ep, reader, refNow: refNow, now: now)
        }
        // Keep a few seconds lined up.
        guard let t = timeline else { return }
        while (nextFrame / reader.sampleRate - t.ref) / t.rate < now - t.wall + Self.ahead {
            guard let buf = reader.piece(at: nextFrame, count: Int(Self.piece * reader.sampleRate), rate: t.rate) else { return }
            nextFrame += Double(buf.frameLength) * t.rate
            node.scheduleBuffer(buf)
        }
    }

    /// Start a little ahead of where the TV is, far enough for the sound to reach the ears (Bluetooth) in time.
    private func begin(_ ep: String, _ reader: SoundtrackReader, refNow: Double, now: Double) {
        let session = AVAudioSession.sharedInstance()
        let outDelay = session.outputLatency + session.ioBufferDuration
        let lead = max(0, outDelay - adjustment) + 0.15
        let at = max(0, refNow + lead * rate)
        nextFrame = at * reader.sampleRate
        guard let buf = reader.piece(at: nextFrame, count: Int(Self.piece * reader.sampleRate), rate: rate) else { return }
        for c in 0..<Int(buf.format.channelCount) {        // fade in over 20 ms, so it doesn't click
            let n = min(Int(buf.frameLength), Int(0.02 * reader.sampleRate))
            for i in 0..<n { buf.floatChannelData![c][i] *= Float(i) / Float(n) }
        }
        nextFrame += Double(buf.frameLength) * rate
        // `at` is where the TV will be at this moment; it's later than now + lead near the very start of the file.
        let tvAt = now + (at - refNow) / rate
        let wait = tvAt + adjustment - outDelay - Date().timeIntervalSince1970
        let late = max(0, -wait)       // reading took longer than allowed for: say so, so that it's put right
        start()
        node.scheduleBuffer(buf, at: AVAudioTime(hostTime: mach_absolute_time() + AVAudioTime.hostTime(forSeconds: max(0, wait))))
        timeline = (ep, at, tvAt + late, rate, adjustment)
        onPlay?(NarrationClip(episode: ep, start: at, end: reader.length / reader.sampleRate), tvAt + adjustment)
    }
}
