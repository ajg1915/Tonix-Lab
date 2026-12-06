# Karaoke

An Android karaoke app. Sing into a USB / Type-C mic while the backing track plays in your wireless earbuds, then keep the recording.

## What it does

- **Songs**: add backing tracks (MP3, M4A, WAV, OGG, FLAC) from your phone and keep them in a list.
- **Lyrics**: paste lyrics for each song or load a `.txt` / `.lrc` file. LRC lyrics (`[01:23.45] line`) light up in time; plain lyrics scroll along with the song.
- **Sing**: the mic comes from your Type-C mic and the music goes to your wireless buds, at the same time. The app measures the Bluetooth delay and lines your voice up with the track. Settings has an Align slider for a manual nudge.
- **Voice effects**: Dry, Studio, Hall, Echo, Old Soul and Stadium. Your voice is recorded clean, and the effect is added when the recording is mixed.
- **Recordings**: play, download (M4A or WAV, to Downloads › Karaoke), share or delete your takes. Each one is also saved in **Music › Karaoke** on the phone.

## Install

Every change to this folder pushed to `main` is built for free by GitHub Actions and published to the **karaoke-latest** release:
https://github.com/ajg1915/Tonix-Lab/releases/download/karaoke-latest/Karaoke.apk

Android installs an update only if it is signed with the same key as the version already on the phone. To keep one key across builds, add a repository secret named `KARAOKE_KEYSTORE` that holds the base64 of a debug keystore. Until that secret exists, uninstall the old version before installing a new one.

## Build it yourself

Open the `karaoke` folder in Android Studio, or run:

```
gradle :app:assembleDebug
```

Needs JDK 17 and Android SDK 34. Phones need Android 10 or newer.

## Code

| File | What it is |
| --- | --- |
| `MainActivity.kt` | The three screens: Songs, Sing, Recordings |
| `Engine.kt` | Live audio: mic in, music out, Bluetooth delay sync, recording |
| `TrackDecoder.kt` | Opens songs with Android's own decoder |
| `Fx.kt` | Voice effects: low cut, compressor, echo, reverb |
| `Mixer.kt` | Mixes your voice and the song into the final WAV |
| `Store.kt` | Song library, recordings, lyrics parsing |

No third-party libraries are used.
