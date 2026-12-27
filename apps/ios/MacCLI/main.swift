// Mac command-line harness for the same code the phone app runs.
// usage: adlab transcribe <audio> <out.json>
//        adlab classify <transcript.json> <out.json> [batch size]
//        adlab fingerprint <audio files...>
//        adlab season <media/show dir> <out dir> [E01 E02 ...]
//            Runs the phone pipeline on a show: media/<show>/ad/<ep>.mp3 with subs/<ep>.srt.
//            Writes <out>/<ep>_pipeline.json and <out>/<ep>_voice.json, plus <out>/season.json timings.
//        adlab voice <media/show dir> <pipeline dir> <out dir> [E01 E02 ...]
//        adlab synctest <media/show dir> <session.wav> <out log.json>
//            Replays a recording (16 kHz mono WAV, e.g. from tools/tv_session.py) through the
//            phone's sync engine as if it came from the mic; wall time starts at 0.
//            Reruns only the voice stage on existing <pipeline dir>/<ep>_pipeline.json files.

import AVFoundation
import Foundation

func now() -> Double { Date().timeIntervalSince1970 }
/// Prints each new step, and every 10 percent of it.
func printer(_ name: String = "") -> StepProgress {
    let last = LockedValue("")
    return { step, part in
        let line = "  \(name)\(step)" + (part.map { ", \(Int($0 * 10) * 10) percent" } ?? "")
        if line != last.value { last.value = line; print(line); fflush(stdout) }
    }
}
let args = CommandLine.arguments
let enc = JSONEncoder(); enc.outputFormatting = [.prettyPrinted]

switch args.count > 1 ? args[1] : "" {
case "transcribe":
    let t0 = now()
    let segs = try await transcribeFile(URL(fileURLWithPath: args[2]))
    let dt = now() - t0
    try enc.encode(segs).write(to: URL(fileURLWithPath: args[3]))
    let audio = segs.last?.end ?? 0
    print(String(format: "%d segments, %d words, %.0fs audio in %.1fs (%.0fx real time)",
                 segs.count, segs.reduce(0) { $0 + $1.words.count }, audio, dt, audio / dt))
case "classify":
    print("language model:", languageModelStatus())
    let segs = try JSONDecoder().decode([TranscriptSegment].self, from: Data(contentsOf: URL(fileURLWithPath: args[2])))
    let t0 = now()
    let batch = args.count > 4 ? Int(args[4])! : 12
    let out = await classifyLines(segs.map(\.text), batchSize: batch) { n in if n % 50 == 0 { print("  \(n)/\(segs.count)") } }
    try enc.encode(out).write(to: URL(fileURLWithPath: args[3]))
    let counts = Dictionary(grouping: out, by: \.kind).mapValues(\.count)
    print(String(format: "%d lines in %.1fs", out.count, now() - t0), counts)
case "fingerprint":
    var total = 0.0, audio = 0.0, n = 0
    for path in args.dropFirst(2) {
        let (_, t) = try fingerprintFile(URL(fileURLWithPath: path))
        total += t.total; audio += t.audioSeconds; n += t.fingerprints
        print(String(format: "%@: %d fingerprints, decode %.2fs spectrogram %.2fs peaks %.2fs pairs %.2fs",
                     t.file, t.fingerprints, t.decode, t.spectrogram, t.peaks, t.pairs))
    }
    print(String(format: "TOTAL %.0f min audio, %d fingerprints in %.1fs", audio / 60, n, total))
case "subs":
    // adlab subs <transcript.json> <file.srt>: print one match fraction per phrase
    let segs = try JSONDecoder().decode([TranscriptSegment].self, from: Data(contentsOf: URL(fileURLWithPath: args[2])))
    let srt = try String(contentsOfFile: args[3], encoding: .utf8)
    let t0 = now()
    let f = subtitleMatchFractions(segments: segs, srt: srt)
    FileHandle.standardError.write(String(format: "matched in %.3fs\n", now() - t0).data(using: .utf8)!)
    print(f.map { String(format: "%.4f", $0) }.joined(separator: "\n"))
case "season":
    let media = URL(fileURLWithPath: args[2]), outDir = URL(fileURLWithPath: args[3])
    try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)
    var eps = Array(args.dropFirst(4))
    if eps.isEmpty {
        eps = try FileManager.default.contentsOfDirectory(atPath: media.appendingPathComponent("subs").path)
            .filter { $0.hasSuffix(".srt") }.map { String($0.dropLast(4)) }.sorted()
    }
    print("language model:", languageModelStatus(), "| episodes:", eps.joined(separator: " "))
    var inputs: [VoiceEpisodeInput] = []
    var timing: [[String: Any]] = []
    let t0 = now()
    // Any audio file the app can use, not only MP3.
    let inAD = try FileManager.default.contentsOfDirectory(at: media.appendingPathComponent("ad"), includingPropertiesForKeys: nil)
        .filter { audioExtensions.contains($0.pathExtension.lowercased()) }
    let audios = eps.map { ep in inAD.first { $0.deletingPathExtension().lastPathComponent == ep } ?? media.appendingPathComponent("ad/\(ep).mp3") }
    let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("adlab-voice-\(ProcessInfo.processInfo.processIdentifier)")
    // As the app does: voice isolation alongside stage 1, and each episode transcribed while the one
    // before is labelled, only with SIDE_BY_SIDE=1 (the phone's language model refuses requests then).
    let sequential = ProcessInfo.processInfo.environment["SIDE_BY_SIDE"] != "1"
    transcribeAhead = !sequential
    let isolation = sequential ? nil : VoiceIsolationJob(audio: audios, tmp: tmp)
    // As in the app, an episode may have no subtitles.
    let srts = eps.map { ep in
        let srt = try? String(contentsOf: media.appendingPathComponent("subs/\(ep).srt"), encoding: .utf8)
        if srt == nil { print("\(ep): no subtitles, so this is slower and less accurate") }
        return srt ?? ""
    }
    func record(_ n: Int, _ r: EpisodePipelineResult) throws {
        let ep = eps[n]
        try JSONSerialization.data(withJSONObject: r.phrases, options: [.prettyPrinted]).write(to: outDir.appendingPathComponent("\(ep)_pipeline.json"))
        try enc.encode(r.segments).write(to: outDir.appendingPathComponent("\(ep)_transcript.json"))
        print(String(format: "%@: %d phrases, transcribed %.1f s, %d asked, labelled %.1f s, %d narration, %d refused/unclear (at %.0f s)",
                     ep, r.segments.count, r.transcribeSeconds, r.asked, r.labelSeconds, r.narration, r.refused, now() - t0))
        timing.append(["episode": ep, "phrases": r.segments.count, "transcribeSeconds": r.transcribeSeconds,
                       "labelSeconds": r.labelSeconds, "asked": r.asked, "narration": r.narration, "refused": r.refused])
        inputs.append(VoiceEpisodeInput(name: ep, audio: audios[n], phrases: r.phrases.compactMap(PipelinePhrase.init)))
    }
    if sequential {
        for n in eps.indices { try record(n, try await runEpisodePipeline(audio: audios[n], srt: srts[n], progress: printer(eps.count == 1 ? "" : "\(eps[n]): "))) }
    } else {
        try await runEpisodesPipeline(Array(zip(audios, srts))) { n, r in try record(n, r) }
    }
    let stage1 = now() - t0
    let v: VoiceSeasonResult
    if let isolation { v = try await runVoiceStage(inputs, isolation: isolation, progress: printer()) }
    else { v = try await runVoiceStage(inputs, tmp: tmp, progress: printer()) }
    for e in v.episodes {
        try JSONSerialization.data(withJSONObject: e.phrases, options: [.prettyPrinted]).write(to: outDir.appendingPathComponent("\(e.name)_voice.json"))
        print(String(format: "%@: voice scored in %.1f s, %d dropped, %d added", e.name, e.scoreSeconds, e.vetoed, e.rescued))
    }
    print(String(format: "stage 1 (transcribe and label) finished at %.0f s", stage1))
    print(String(format: "voice: isolated and decoded in %.1f s, clips cut in %.1f s, trained on %d narrator and %d other clips in %.1f s, scored in %.1f s; total %.0f s",
                 v.decodeSeconds, v.clipSeconds, v.narratorClips, v.otherClips, v.trainSeconds,
                 v.episodes.reduce(0) { $0 + $1.scoreSeconds }, now() - t0))
    let summary: [String: Any] = ["episodes": timing, "trainSeconds": v.trainSeconds, "narratorClips": v.narratorClips,
                                  "otherClips": v.otherClips, "totalSeconds": now() - t0]
    try JSONSerialization.data(withJSONObject: summary, options: [.prettyPrinted]).write(to: outDir.appendingPathComponent("season.json"))
case "voice":
    let media = URL(fileURLWithPath: args[2]), pipeDir = URL(fileURLWithPath: args[3]), outDir = URL(fileURLWithPath: args[4])
    try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)
    var eps = Array(args.dropFirst(5))
    if eps.isEmpty {
        eps = try FileManager.default.contentsOfDirectory(atPath: pipeDir.path)
            .filter { $0.hasSuffix("_pipeline.json") }.map { String($0.dropLast(14)) }.sorted()
    }
    let inputs = try eps.map { ep -> VoiceEpisodeInput in
        let raw = try JSONSerialization.jsonObject(with: Data(contentsOf: pipeDir.appendingPathComponent("\(ep)_pipeline.json"))) as? [[String: Any]] ?? []
        return VoiceEpisodeInput(name: ep, audio: media.appendingPathComponent("ad/\(ep).mp3"), phrases: raw.compactMap(PipelinePhrase.init))
    }
    let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("adlab-voice-\(ProcessInfo.processInfo.processIdentifier)")
    let v = try await runVoiceStage(inputs, tmp: tmp)
    for e in v.episodes {
        try JSONSerialization.data(withJSONObject: e.phrases, options: [.prettyPrinted]).write(to: outDir.appendingPathComponent("\(e.name)_voice.json"))
        print(String(format: "%@: %d dropped, %d added", e.name, e.vetoed, e.rescued))
    }
    print(String(format: "voice: trained on %d narrator and %d other clips in %.1f s", v.narratorClips, v.otherClips, v.trainSeconds))
case "synctest":
    let media = URL(fileURLWithPath: args[2])
    let files = try FileManager.default.contentsOfDirectory(at: media.appendingPathComponent("ad"), includingPropertiesForKeys: nil)
        .filter { ["mp3", "wav"].contains($0.pathExtension) }.sorted { $0.lastPathComponent < $1.lastPathComponent }
    var t0 = now()
    let (cat, built) = try await FingerprintCatalog.loadOrBuild(files: files, dir: URL(fileURLWithPath: "work/\(media.lastPathComponent)/catalog"))
    print(String(format: "catalog: %d episodes, %d hashes %@ in %.1f s", cat.names.count, cat.hashCount, built ? "built" : "loaded", now() - t0))
    let x = try decode(URL(fileURLWithPath: args[3]))
    if let r = ProcessInfo.processInfo.environment["RECENT_S"].flatMap(Double.init) { RECENT_TRACK_S = r }
    if ProcessInfo.processInfo.environment["LONG_CHECK"] == "1" { LONG_CHECK = true }
    // FREE_RUN=1: watch-through mode (settle, then go with the show). PAUSES="t1:t2,t3:t4": press
    // pause at mic time t1 and resume at t2 (seconds), as a viewer would.
    let freeRun = ProcessInfo.processInfo.environment["FREE_RUN"] == "1"
    let gaps: [(Double, Double)] = (ProcessInfo.processInfo.environment["GAPS"] ?? "").split(separator: ",").compactMap {
        let f = $0.split(separator: ":").compactMap { Double($0) }; return f.count == 2 ? (f[0], f[1]) : nil }
    let pauses: [(Double, Double)] = (ProcessInfo.processInfo.environment["PAUSES"] ?? "").split(separator: ",").compactMap {
        let f = $0.split(separator: ":").compactMap { Double($0) }; return f.count == 2 ? (f[0], f[1]) : nil }
    let engine = SyncEngine(catalog: cat)
    if freeRun { engine.settleSeconds = SETTLE_S }
    // ADVERTS=1: detect advert breaks (watch-through mode). AD_DEBUG=1 prints each free check's evidence.
    if ProcessInfo.processInfo.environment["ADVERTS"] == "1" { engine.detectAdverts = true }
    let env = ProcessInfo.processInfo.environment
    if env["SPEED"] == "1" { engine.matchSpeed = true }      // SPEED=1: the Watch tab's "Match the TV's speed"
    if let v = env["AD_MIN_PEAKS"].flatMap(Int.init) { AD_MIN_PEAKS = v }
    if let v = env["AD_MAX_VOTES"].flatMap(Int.init) { AD_MAX_VOTES = v }
    if let v = env["AD_CHECKS"].flatMap(Int.init) { AD_CHECKS = v }
    if let v = env["AD_WEAK"].flatMap(Double.init) { AD_WEAK = v }
    if let v = env["AD_LEVEL"].flatMap(Double.init) { AD_LEVEL = v }
    if let v = env["AD_MAX_NEAR"].flatMap(Int.init) { AD_MAX_NEAR = v }
    if let v = env["AD_NARRATION"].flatMap(Double.init) { AD_NARRATION = v }
    if env["AD_NARRATION_RESET"] == "1" { AD_NARRATION_RESET = true }
    if env["AD_NARRATION_RESET"] == "0" { AD_NARRATION_RESET = false }
    if let v = env["AD_NARRATION_LOUD"].flatMap(Double.init) { AD_NARRATION_LOUD = v }
    if let v = env["AD_WINDOW_S"].flatMap(Double.init) { AD_WINDOW_S = v }
    if let v = env["AD_CATCHUP_MAX"].flatMap(Double.init) { AD_CATCHUP_MAX = v }
    if let v = env["AD_CATCHUP_MIN"].flatMap(Double.init) { AD_CATCHUP_MIN = v }
    if let v = env["FREE_CHECK_EVERY"].flatMap(Double.init) { FREE_CHECK_EVERY = v }
    if env["AD_DEBUG"] == "1" { engine.adDebug = { t, c, l, p in print(String(format: "ADDBG %.1f %.2f %.2f %d %d %d %d", t, c, l, p.peaks, p.near, p.best, p.second)) } }
    if let only = ProcessInfo.processInfo.environment["ONLY_EP"], let i = cat.names.firstIndex(of: only) { engine.onlyEpisode = i }   // ONLY_EP=E02
    // Narration intervals from the Mac pipeline run (output/<show>/mac), if present.
    let show = media.lastPathComponent
    if ProcessInfo.processInfo.environment["NO_NARRATION"] == nil {
        let nd = ProcessInfo.processInfo.environment["NARRATION_DIR"] ?? "output/\(show)/mac"
        engine.narration = loadNarration(names: cat.names, dirs: [URL(fileURLWithPath: nd)])
    }
    print("narration intervals:", engine.narration.map(\.count))
    engine.onEvent = { e in
        if e.kind == "lock" || e.kind == "lost" || e.kind == "advert" || e.kind == "speed" {
            print(String(format: "%7.1f s  %@ %@ %@", e.micTime, e.kind == "speed" ? "speed (\(e.state))" : e.kind, e.episode ?? "", e.position.map { String(format: "%.2f", $0) } ?? ""))
        }
    }
    t0 = now()
    let chunk = Int(0.1 * SR)
    var i = 0
    while i < x.count {
        let j = min(x.count, i + chunk)
        // GAPS="t1:t2": drop the audio between t1 and t2 (the app was suspended) and report the gap.
        if let g = gaps.first(where: { Double(i) / SR >= $0.0 && Double(i) / SR < $0.1 }) {
            let skipTo = min(x.count, Int(g.1 * SR))
            engine.noteGap(seconds: Double(skipTo - i) / SR)
            i = skipTo; continue
        }
        for (p, r) in pauses {
            if Double(i) / SR < p && Double(j) / SR >= p { engine.pause() }
            if Double(i) / SR < r && Double(j) / SR >= r { engine.resync(nearLast: true) }
        }
        engine.append(Array(x[i..<j]), wallAtEnd: Double(j) / SR)
        i = j
    }
    print(String(format: "replayed %.0f s of audio in %.1f s, %d events", Double(x.count) / SR, now() - t0, engine.events.count))
    try enc.encode(engine.events).write(to: URL(fileURLWithPath: args[4]))
case "unzip":
    // adlab unzip <zip> <out dir>: test the app's zip reader (Shared/Zip.swift).
    let z = try ZipArchive(url: URL(fileURLWithPath: args[2])), outDir = URL(fileURLWithPath: args[3])
    try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)
    for e in z.entries where !e.isDirectory {
        let dest = outDir.appendingPathComponent((e.name as NSString).lastPathComponent)
        try z.extract(e, to: dest)
        print(e.name, e.method, e.size, "->", episodeCode(from: (e.name as NSString).lastPathComponent) ?? "no episode number")
    }
case "isolate":
    // adlab isolate <media/show> <narration dir> <out dir> [episodes]: voice-isolated narration per episode.
    let media = URL(fileURLWithPath: args[2]), narrDir = URL(fileURLWithPath: args[3]), outDir = URL(fileURLWithPath: args[4])
    try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)
    let files = try FileManager.default.contentsOfDirectory(at: media.appendingPathComponent("ad"), includingPropertiesForKeys: nil)
        .filter { $0.pathExtension == "mp3" }.sorted { $0.lastPathComponent < $1.lastPathComponent }
    let names = files.map { $0.deletingPathExtension().lastPathComponent }
    let want = Set(args.dropFirst(5))
    let narr = loadNarration(names: names, dirs: [narrDir], tail: Double(ProcessInfo.processInfo.environment["TAIL"] ?? "") ?? NARRATION_TAIL)
    for (f, (ep, iv)) in zip(files, zip(names, narr)) where want.isEmpty || want.contains(ep) {
        let t0 = now()
        let clips = narrationClips(episode: ep, intervals: iv)
        try isolateNarration(source: f, clips: clips, to: outDir.appendingPathComponent("\(ep).caf"))
        print(String(format: "%@: %d clips isolated in %.1f s", ep, clips.count, now() - t0))
    }
case "prepare":
    // adlab prepare <media/show> <results dir> <out dir> [episodes]: what the app does after finding the narration.
    // Applies the final rules to <results>/<ep>_voice.json, then writes <out>/<ep>.fp (fingerprints), <ep>.caf
    // (cleaned narration) and <ep>.key (the clips it was made from).
    let media = URL(fileURLWithPath: args[2]), results = URL(fileURLWithPath: args[3]), outDir = URL(fileURLWithPath: args[4])
    try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)
    let want = Set(args.dropFirst(5))
    let files = try FileManager.default.contentsOfDirectory(at: media.appendingPathComponent("ad"), includingPropertiesForKeys: nil)
        .filter { audioExtensions.contains($0.pathExtension.lowercased()) && (want.isEmpty || want.contains($0.deletingPathExtension().lastPathComponent)) }
        .sorted { $0.lastPathComponent < $1.lastPathComponent }
    let step = printer()
    try await FingerprintCatalog.buildMissing(files: files, dir: outDir, fraction: { step("making the fingerprints", $0) })
    for f in files {
        let t0 = now(), ep = f.deletingPathExtension().lastPathComponent, voice = results.appendingPathComponent("\(ep)_voice.json")
        if let rows = try JSONSerialization.jsonObject(with: Data(contentsOf: voice)) as? [[String: Any]] {
            let srt = try? String(contentsOf: media.appendingPathComponent("subs/\(ep).srt"), encoding: .utf8)
            let r = redecideVoiceRows(rows, translations: true, srt: srt)
            if r.changed > 0 { try JSONSerialization.data(withJSONObject: r.rows, options: [.prettyPrinted]).write(to: voice, options: .atomic) }
        }
        let clips = narrationClips(episode: ep, intervals: loadNarration(names: [ep], dirs: [results], tail: NARRATION_TAIL)[0])
        try isolateNarration(source: f, clips: clips, to: outDir.appendingPathComponent("\(ep).caf")) { step("cleaning up the narration", $0) }
        try narrationClipKey(clips).write(to: outDir.appendingPathComponent("\(ep).key"), atomically: true, encoding: .utf8)
        print(String(format: "%@: fingerprints made, %d clips cleaned in %.0f s", ep, clips.count, now() - t0))
    }
case "peakcheck":
    // adlab peakcheck <audio>: the stretch-at-a-time peaks (used for saved fingerprints) against the all-at-once ones.
    let x = try decode(URL(fileURLWithPath: args[2]))
    let (S, frames, bins) = spectrogram(x)
    let whole = Set(peaks(S, frames, bins).map { Int64($0.t) << 16 | Int64($0.f) })
    let parts = Set(soundtrackPeaks(x.map { Int16(max(-32767, min(32767, $0 * 32767))) }).map { Int64($0.t) << 16 | Int64($0.f) })
    print("all at once \(whole.count), in stretches \(parts.count), the same \(whole.intersection(parts).count)")
case "soundtrack":
    // adlab soundtrack <audio> [start s] [seconds] [rate]: read the soundtrack in pieces as the app's full
    // soundtrack mode does, and compare with the same stretch read in one go. Prints the largest difference
    // and the time taken per piece.
    let url = URL(fileURLWithPath: args[2])
    let start = args.count > 3 ? Double(args[3])! : 60, seconds = args.count > 4 ? Double(args[4])! : 20, rate = args.count > 5 ? Double(args[5])! : 1
    let r = try SoundtrackReader(url), sr = r.sampleRate
    var pieces: [Float] = [], frame = start * sr, slowest = 0.0
    while Double(pieces.count) < seconds * sr {
        let t = now()
        guard let b = r.piece(at: frame, count: Int(2 * sr), rate: rate) else { break }
        slowest = max(slowest, now() - t)
        pieces += UnsafeBufferPointer(start: b.floatChannelData![0], count: Int(b.frameLength))
        frame += Double(b.frameLength) * rate
    }
    // The reference: decoded from the very start without seeking, as the fingerprints are.
    let f = try AVAudioFile(forReading: url)
    let last = min(Int(f.length), Int((start + seconds * rate) * sr) + 8)
    var whole: [Float] = []
    while whole.count < last, let b = AVAudioPCMBuffer(pcmFormat: f.processingFormat, frameCapacity: 1 << 16) {
        try f.read(into: b)
        if b.frameLength == 0 { break }
        whole += UnsafeBufferPointer(start: b.floatChannelData![0], count: Int(b.frameLength))
    }
    var worst: Float = 0, loudest: Float = 0
    for (n, v) in pieces.enumerated() {
        let p = start * sr + Double(n) * rate, i = Int(p), t = Float(p - Double(i))
        guard i > 0, i + 2 < whole.count else { break }
        let a = whole[i - 1], b = whole[i], d = whole[i + 1], e = whole[i + 2]
        let want = b + 0.5 * t * (d - a + t * (2 * a - 5 * b + 4 * d - e + t * (3 * (b - d) + e - a)))
        worst = max(worst, abs(v - want)); loudest = max(loudest, abs(want))
    }
    print(String(format: "%.1f s in pieces at rate %.4f: largest difference %.5f (loudest sample %.3f), slowest piece %.1f ms",
                 Double(pieces.count) / sr, rate, worst, loudest, slowest * 1000))
default:
    print("usage: adlab transcribe <audio> <out.json> | classify <transcript.json> <out.json> [batch] | fingerprint <files...> | season <media/show> <out dir> [episodes]")
}
