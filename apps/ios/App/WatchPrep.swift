// Getting a title ready to watch, after its narration has been found: the fingerprints the Sync tab
// recognises the programme by, and the voice-isolated narration it plays. Both are kept in Caches
// per title and remade only when their inputs change. Done at the end of preparing a title (Library),
// so the Sync tab starts at once; the Sync tab still makes anything missing.
import AVFoundation
import Foundation

enum WatchPrep {
    static let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
    static func fingerprintDir(_ key: String) -> URL { caches.appendingPathComponent("Fingerprints/\(key)") }
    static func cleanDir(_ key: String) -> URL { caches.appendingPathComponent("CleanNarration/\(key)") }

    /// Narration intervals per episode name (E01 …), from the detection results.
    static func narration(files: [URL], dirs: [URL]) -> [String: [(start: Double, end: Double)]] {
        let names = files.map { $0.deletingPathExtension().lastPathComponent }
        return Dictionary(uniqueKeysWithValues: zip(names, loadNarration(names: names, dirs: dirs, tail: NARRATION_TAIL)))
    }

    /// Use what a Mac made for one episode (`<episode>.fp`, `.caf` and `.key` in `from`), as far as it's usable.
    /// Whatever isn't there or doesn't fit is made here as usual.
    static func adopt(_ src: URL, from: URL, key: String) {
        let ep = src.deletingPathExtension().lastPathComponent, fm = FileManager.default
        _ = FingerprintCatalog.adopt(from.appendingPathComponent("\(ep).fp"), for: src, dir: fingerprintDir(key))
        let caf = from.appendingPathComponent("\(ep).caf"), k = from.appendingPathComponent("\(ep).key"), dir = cleanDir(key)
        guard fm.fileExists(atPath: k.path), let made = try? AVAudioFile(forReading: caf), made.length > 0 else { return }
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        // The key last: without it, a half-finished move isn't used.
        for (a, name) in [(caf, "\(ep).caf"), (k, "\(ep).key")] {
            try? fm.removeItem(at: dir.appendingPathComponent("\(ep).key"))
            try? fm.removeItem(at: dir.appendingPathComponent(name))
            guard (try? fm.moveItem(at: a, to: dir.appendingPathComponent(name))) != nil else { return }
        }
    }

    /// The cleaned narration file for one episode if it is up to date, else nil.
    static func cleaned(_ src: URL, intervals: [(start: Double, end: Double)], key: String) -> URL? {
        let ep = src.deletingPathExtension().lastPathComponent, dir = cleanDir(key)
        let dest = dir.appendingPathComponent("\(ep).caf")
        let k = narrationClipKey(narrationClips(episode: ep, intervals: intervals))
        guard (try? String(contentsOf: dir.appendingPathComponent("\(ep).key"), encoding: .utf8)) == k,
              FileManager.default.fileExists(atPath: dest.path) else { return nil }
        return dest
    }

    /// Make one episode's cleaned narration (Apple voice isolation). Returns the file, or nil on failure.
    static func clean(_ src: URL, intervals: [(start: Double, end: Double)], key: String,
                      fraction: (@Sendable (Double) -> Void)? = nil) async -> URL? {
        if let done = cleaned(src, intervals: intervals, key: key) { return done }
        let ep = src.deletingPathExtension().lastPathComponent, dir = cleanDir(key)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let clips = narrationClips(episode: ep, intervals: intervals)
        let dest = dir.appendingPathComponent("\(ep).caf")
        let ok = await Task.detached(priority: .userInitiated) { () -> Bool in
            do { try isolateNarration(source: src, clips: clips, to: dest, progress: fraction); return true } catch { return false }
        }.value
        guard ok else { try? FileManager.default.removeItem(at: dest); return nil }
        try? narrationClipKey(clips).write(to: dir.appendingPathComponent("\(ep).key"), atomically: true, encoding: .utf8)
        return dest
    }

    /// True if both the fingerprints and every episode's cleaned narration are up to date.
    static func isPrepared(files: [URL], narrationDirs: [URL], key: String) -> Bool {
        guard FingerprintCatalog.isSaved(files: files, dir: fingerprintDir(key)) else { return false }
        let narr = narration(files: files, dirs: narrationDirs)
        return files.allSatisfy { cleaned($0, intervals: narr[$0.deletingPathExtension().lastPathComponent] ?? [], key: key) != nil }
    }

    /// Build the fingerprints and clean every episode's narration. `progress` gets plain-language steps
    /// and the episode being worked on.
    static func prepare(files: [URL], narrationDirs: [URL], key: String,
                        fraction: (@Sendable (Double) -> Void)? = nil,
                        progress: @escaping @MainActor (String, String?) -> Void) async throws {
        // One episode at a time, each saved as it's done, so a stop part-way loses at most one episode.
        let dir = fingerprintDir(key)
        let name = { (f: URL) in f.deletingPathExtension().lastPathComponent }
        let todo = files.filter { !FingerprintCatalog.isSaved(files: [$0], dir: dir) }
        func fpMessage(_ n: Int) -> String {
            todo.count == 1 ? "Preparing the fingerprints for following the programme."
                            : "Preparing the fingerprints for following the programme, \(n) of \(todo.count)."
        }
        if let first = todo.first {
            await progress(fpMessage(1), name(first))
            try await FingerprintCatalog.buildMissing(files: files, dir: dir, allEpisodes: true, fraction: fraction) { done, total in
                // Its list is made again inside, so check the index (the Watch tab may have built one meanwhile).
                if done < total, done < todo.count { await progress(fpMessage(done + 1), name(todo[done])) }
            }
        }
        let narr = narration(files: files, dirs: narrationDirs)
        let toClean = files.filter { cleaned($0, intervals: narr[name($0)] ?? [], key: key) == nil }
        for (n, f) in toClean.enumerated() {
            await progress(toClean.count == 1 ? "Cleaning up the narration." : "Cleaning up the narration, \(n + 1) of \(toClean.count).", name(f))
            _ = await clean(f, intervals: narr[name(f)] ?? [], key: key, fraction: fraction)
        }
    }
}
