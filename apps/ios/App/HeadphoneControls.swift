// The play/pause button on headphones and smart glasses, and the lock screen's controls: play/pause does
// what Pause and Resume do on the Watch tab, and next track does Re-sync.
//
// iOS sends these only to the app whose sound doesn't mix with other apps', so SyncController leaves out
// .mixWithOthers while they're in use (and keeps it when another app is already playing, so that
// starting to listen never stops a film that's being sent to the TV from this phone).
import Foundation
import MediaPlayer

@MainActor
final class HeadphoneControls {
    private var targets: [(MPRemoteCommand, Any)] = []

    func enable(play: @escaping @MainActor () -> Void, pause: @escaping @MainActor () -> Void,
                toggle: @escaping @MainActor () -> Void, next: @escaping @MainActor () -> Void) {
        disable()
        let c = MPRemoteCommandCenter.shared()
        for (command, action) in [(c.playCommand, play), (c.pauseCommand, pause), (c.togglePlayPauseCommand, toggle), (c.nextTrackCommand, next)] {
            command.isEnabled = true
            targets.append((command, command.addTarget { _ in
                Task { @MainActor in action() }
                return .success
            }))
        }
    }

    func show(title: String, playing: Bool) {
        MPNowPlayingInfoCenter.default().nowPlayingInfo = [
            MPMediaItemPropertyTitle: title, MPMediaItemPropertyArtist: "AD Sync",
            MPNowPlayingInfoPropertyIsLiveStream: true, MPNowPlayingInfoPropertyPlaybackRate: playing ? 1.0 : 0.0,
        ]
        MPNowPlayingInfoCenter.default().playbackState = playing ? .playing : .paused
    }

    func disable() {
        for (command, target) in targets { command.removeTarget(target); command.isEnabled = false }
        targets = []
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
        MPNowPlayingInfoCenter.default().playbackState = .stopped
    }
}
