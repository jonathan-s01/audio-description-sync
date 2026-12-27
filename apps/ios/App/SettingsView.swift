// Settings tab: AudioVault account, subtitles, narration, then Developer tools (the Tuning and Lab
// tabs, test recordings, the Tuning options and saved answers).
import SwiftUI

struct SettingsView: View {
    @Environment(LabelStore.self) private var store
    @Environment(AudioVault.self) private var vault
    @Environment(SyncController.self) private var syncController
    @AppStorage(Developer.key) private var developer = false
    @AppStorage(PrepareMode.key) private var prepareMode = PrepareMode.phone
    @AppStorage("subs.auto") private var autoSubtitles = true
    @AppStorage("subs.remaining") private var subsRemaining = -1
    @AppStorage("subs.remainingAt") private var subsRemainingAt = 0.0
    @State private var showLogin = false
    @AppStorage("sync.saveMic") private var saveMic = true
    @State private var hasSubtitleKey = false
    @State private var ownKey = SubtitleKey.load() != nil
    @State private var newKey = ""
    @AppStorage("tuning.show") private var showFilter = "all"
    @AppStorage("tuning.skipAnswered") private var skipAnswered = true
    @AppStorage("tuning.autoplay") private var autoplay = false
    @AppStorage("tuning.showText") private var showText = false
    @State private var confirmClear = false
    @State private var message: String?

    var body: some View {
        @Bindable var sync = syncController
        return NavigationStack {
            Form {
                Section {
                    if vault.signedIn {
                        LabeledContent("Account", value: "Signed in")
                        LabeledContent("Downloads today", value: "\(vault.downloadsToday) of \(AudioVault.appLimit)")
                        Button("Sign out of AudioVault") { Task { await vault.signOut() } }
                    } else {
                        LabeledContent("Account", value: "Not signed in")
                        Button("Sign in to AudioVault") { showLogin = true }
                    }
                } header: { Text("AudioVault") } footer: {
                    Text("Shows and movies with audio description come from AudioVault. It allows \(AudioVault.dailyLimit) downloads a day per account; the app stops at \(AudioVault.appLimit) so your account stays safe.")
                }

                Section {
                    Toggle("Get subtitles automatically", isOn: $autoSubtitles)
                    LabeledContent("Language", value: "English")
                    LabeledContent("OpenSubtitles", value: hasSubtitleKey ? "Key added" : "No key")
                    if ownKey {
                        Button("Remove my OpenSubtitles key", role: .destructive) { setKey(nil) }
                    } else {
                        SecureField("OpenSubtitles API key", text: $newKey)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .submitLabel(.done)
                            .onSubmit { saveKey() }
                        Button("Save key") { saveKey() }
                            .disabled(newKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    if subsRemaining >= 0, Calendar.current.isDateInToday(Date(timeIntervalSince1970: subsRemainingAt)) {
                        LabeledContent("Subtitle downloads left today", value: "\(subsRemaining)")
                    }
                } header: { Text("Subtitles") } footer: {
                    Text("After a download, the app gets English subtitles from OpenSubtitles for each episode or film. They help it tell the describer apart from the characters. Without them it still works, but it's slower and less accurate. This needs a key: on opensubtitles.com, sign in, open your profile's API consumers page, add a consumer and paste its key here. It's kept in this phone's keychain.")
                }

                Section {
                    Toggle("Play narration", isOn: $sync.playNarration)
                    TimingAdjustment()
                } header: { Text("Narration") } footer: {
                    Text("If the narration sounds early or late against the TV, move it in 20 millisecond steps. The setting is kept for each pair of headphones.")
                }

                Section {
                    Toggle("Use the headphone button", isOn: $sync.headphoneButtons)
                } header: { Text("Headphones and glasses") } footer: {
                    Text("On: play/pause on your headphones or glasses pauses and resumes the narration, and next track re-syncs. It doesn't pause the TV. If another app is playing when you start listening, the button stays with that app. Changes apply the next time you start listening.")
                }

                Section {
                    Picker("After a download", selection: $prepareMode) {
                        Text("Find the narration on this phone").tag(PrepareMode.phone)
                        Text("Wait for my Mac to find it").tag(PrepareMode.mac)
                        Text("Use the full soundtrack").tag(PrepareMode.soundtrack)
                    }
                    .pickerStyle(.inline)
                } header: { Text("Preparing titles") } footer: {
                    Text("Finding the narration uses the most battery. A Mac can do it instead, with tools/process_on_mac.py from the AD Sync project. The full soundtrack needs no narration finding: you hear the programme and the describer together.")
                }

                Section {
                    Toggle("Developer tools", isOn: $developer)
                } footer: {
                    Text("Shows the Tuning and Lab tabs, test recordings, and details while watching.")
                }

                if developer {
                Section {
                    Toggle("Save what the microphone hears", isOn: $saveMic)
                } header: { Text("Testing") } footer: {
                    Text("While listening, keeps a recording of the microphone so problems can be replayed and fixed. About 115 megabytes an hour; only the latest session is kept.")
                }

                Section {
                    Picker("Show", selection: $showFilter) {
                        Text("All shows").tag("all")
                        ForEach(store.shows, id: \.id) { s in Text(s.name).tag(s.id) }
                    }
                    Toggle("Skip clips I've answered", isOn: $skipAnswered)
                    Toggle("Play the next clip automatically", isOn: $autoplay)
                    Toggle("Show what the recogniser heard", isOn: $showText)
                } header: {
                    Text("Tuning")
                } footer: {
                    Text("Clips are chosen from each ready title in your Library. Leave the recogniser's text off while checking, so it doesn't sway your answer.")
                }

                Section("Answers") {
                    LabeledContent("Saved answers", value: "\(store.answers.count) of \(store.items.count) clips")
                    if !store.answers.isEmpty {
                        ShareLink(items: [store.answersURL, store.itemsURL]) { Label("Export answers", systemImage: "square.and.arrow.up") }
                        Button("Clear all answers", role: .destructive) { confirmClear = true }
                    }
                    if let message { Text(message) }
                }
                .confirmationDialog("Clear all \(store.answers.count) answers? This can't be undone.",
                                    isPresented: $confirmClear, titleVisibility: .visible) {
                    Button("Clear all answers", role: .destructive) {
                        do { try store.clearAll(); message = "All answers cleared." }
                        catch { message = "The answers couldn't be cleared." }
                    }
                }

                }

                Section("About") {
                    LabeledContent("Version", value: Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "")
                }
            }
            .navigationTitle("Settings")
            .sheet(isPresented: $showLogin) { AudioVaultLoginView() }
            .task { syncController.loadAdjustment(); await vault.refreshSignedIn(); hasSubtitleKey = await OpenSubtitles.shared.hasKey }
        }
    }

    private func saveKey() {
        let k = newKey.trimmingCharacters(in: .whitespacesAndNewlines)
        if !k.isEmpty { setKey(k) }
    }

    private func setKey(_ key: String?) {
        Task {
            let ok = await OpenSubtitles.shared.setKey(key)
            hasSubtitleKey = await OpenSubtitles.shared.hasKey
            if ok { ownKey = key != nil; newKey = "" }
            AccessibilityNotification.Announcement(!ok ? "The key couldn't be saved." : key == nil ? "Key removed." : "Key saved.").post()
        }
    }
}

/// Moves what's played earlier or later; kept for each pair of headphones. Used in Settings and on the Watch tab.
struct TimingAdjustment: View {
    @Environment(SyncController.self) private var controller

    private func words(_ ms: Int) -> String {
        ms == 0 ? "none" : "\(abs(ms)) milliseconds \(ms > 0 ? "later" : "earlier")"
    }

    var body: some View {
        @Bindable var sync = controller
        Stepper(value: $sync.adjustmentMs, in: -500...500, step: 20) {
            Text("Timing adjustment\(sync.outputName.map { " for \($0)" } ?? ""): \(words(sync.adjustmentMs))")
        }
        .accessibilityValue(words(sync.adjustmentMs))
    }
}
