# AD Sync for Android

A first Android app. It plays a described soundtrack in time with the TV, through headphones. It has run only on a simulator with made-up sound: not on a real phone, with a real TV, or with TalkBack.

## The app

`app/` is plain Java with Android's own controls and no other libraries. It needs Android 8 or later.

- **Library**: add a soundtrack (one file per title) and remove it. Adding decodes it and saves its fingerprints and sound; the original file isn't copied.
- **Watch**: start, pause, re-sync, and play earlier or later. It carries on with the screen off. Without headphones it stays silent, so it can't hear itself.
- **Playback** uses a compressed copy in full quality (AAC, up to stereo, about 72 MB an hour in stereo), stored so any moment can be found exactly. Adding a title measures the delay that the phone's own encoder and decoder add. If that fails, or the file's sample rate is below 16,000 or above 48,000, it plays the mono 16,000-samples-a-second sound kept with the fingerprints, which is duller.

To build it, install JDK 21, Gradle 9.5 or later and the Android SDK (platform 36), set `ANDROID_HOME`, then run `gradle :app:assembleDebug` here. `gradle :app:testDebugUnitTest` runs the tests that need no phone. With a phone or simulator connected, `gradle :app:installDebug :app:installDebugAndroidTest`, then `adb shell am instrument -w com.andadapt.adsync.test/com.andadapt.adsync.DeviceTest`, checks decoding, finding the place and playing in time.

## The engine

`engine/` is plain Java using only the standard library, so a Kotlin app can use it as it is. It's a port of the iPhone's engine in `apps/ios/Shared/`.

- **Fingerprints** (`Fingerprint`, `EpisodeFingerprints`): made from a described soundtrack and saved. The files are the same format as the iPhone's, and each app's engine can open the other's.
- **Finding the place and staying in sync** (`FingerprintCatalog`, `SyncEngine`): includes pause, resume, re-sync, gaps in the sound and advert breaks.
- **Speed matching** (`SpeedVariant`, `SpeedWarp`): for films that run about 4% faster on European TV.
- **Subtitles** (`Subtitles`): reads SRT text and works out which spoken phrases the subtitles explain. The rest may be the describer.

The engine takes sound as mono, 16,000 samples a second, with values from -1 to 1. Run it away from the thread that handles the screen. For playback, ask `positionAt` where the programme is now.

It has only been run with made-up sound, on a Mac and an Android simulator.

## Testing it

Run `apps/android/engine/test.sh`. It needs JDK 17 or later, and takes a minute or two. It works in a temporary folder, which it deletes, and downloads nothing.

On a Mac with Xcode's `swiftc`, it also compiles the iPhone's own engine files, gives both engines the same made-up sound, and checks that they agree. These differences are allowed:

- Fingerprints: 99.5% must be the same. Tiny rounding differences change a few.
- Places found, and every entry in the sync log: within 1 millisecond.
- Speed-converted sound: within 0.0001, where full volume is 1.
- Subtitle words and matches: none.

To leave the Swift comparison out, use `test.sh --java`.

If you change a number in the iPhone's engine, change it here too. The comparison will usually fail until you do.

## What remains

- Trying it on a real phone, with a real TV, wired and Bluetooth headphones, and TalkBack.
- Seasons: several episodes in one title.
- Headphone buttons.
- The describer's lines alone: transcription, and finding the narration. The iPhone uses Apple's tools for these, so each needs an Android replacement.
- Reading the narration files that the iPhone's pipeline or a Mac makes.
- AudioVault and OpenSubtitles.
