# Karaoke

An Android karaoke app. Sing into a USB / Type-C mic while the backing track plays in your wireless earbuds, then keep the recording.

## What it does

- **Songs**: add backing tracks (MP3, M4A, WAV, OGG, FLAC) from your phone and keep them in a list.
- **Lyrics**: paste lyrics for each song or load a `.txt` / `.lrc` file. LRC lyrics (`[01:23.45] line`) light up in time; plain lyrics scroll along with the song.
- **Sing**: the mic comes from your Type-C mic and the music goes to your wireless buds, at the same time. The app measures the Bluetooth delay and lines your voice up with the track. Settings has an Align slider for a manual nudge.
- **Camera**: the front camera shows you in the corner of the Sing screen. With Camera on, Record films you while you sing, and the video gets the finished studio sound (your voice effect over the track), lined up with your lips. Tap Camera to turn it off for sound-only takes.
- **My voice in the recording**: a slider on the Sing screen to turn your voice down (or up) against the music in your takes and in your buds.
- **Voice effects**: Dry, Studio, Hall, Echo, Old Soul and Stadium. Your voice is recorded clean, and the effect is added when the recording is mixed.
- **Recordings**: watch, play, download (MP4 video, M4A or WAV, to Downloads › Karaoke), share or delete your takes. Each one is also saved in **Music › Karaoke**, and videos in **Movies › Karaoke**.

## Install

Every change to this folder pushed to `main` is built for free by GitHub Actions and published to the **karaoke-latest** release:
https://github.com/ajg1915/Tonix-Lab/releases/download/karaoke-latest/Karaoke.apk

The app is always signed with the key in `keystore/`, so each new version installs over the old one and your recordings stay. Keep that file: an APK signed with any other key won't update the app.

Reinstalled the app? On Recordings, tap **Bring back my recordings** to restore takes from Music › Karaoke.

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
| `Cam.kt` | Front camera: preview and filming |
| `Video.kt` | Puts the camera clip and the mix together into an MP4, in sync |
| `Engine.kt` | Live audio: mic in, music out, Bluetooth delay sync, recording |
| `TrackDecoder.kt` | Opens songs with Android's own decoder |
| `Fx.kt` | Voice effects: low cut, compressor, echo, reverb |
| `Mixer.kt` | Mixes your voice and the song into the final WAV |
| `Store.kt` | Song library, recordings, lyrics parsing |

No third-party libraries are used.
