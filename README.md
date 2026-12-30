# Duma — Car Voice Translator

Talk to a Chinese-only GAC Aion i60 in English.

Your phone listens for English, translates the command, and speaks Chinese
through the phone speaker so the car's microphone hears it:

> You: “Hey Duma” *(beep)* “open the windows”
> Phone: “你好北鼻” *(pause)* “打开所有车窗”
> Car: opens the windows.

Duma is built for driving: start it before you drive, keep the phone locked,
and use voice only. No phone keyboard while driving.

## Download

Get the latest APK from the [Releases](../../releases) page.

Current release: **v0.1.5** (versionCode 6, Android 8.0 / API 26+).

## Features

- **“Hey Duma” wake word** — offline English recognition (Vosk small model,
  downloaded in-app on first use, ~40 MB). Works with the screen off once
  listening is started. No audio leaves the phone.
- **~24 car commands** — windows, sunroof, air conditioning, temperature,
  fan, trunk, locks, music, volume, navigate home, defrost, seat heating
  and ventilation.
- **Chinese speech output** — speaks the car's wake phrase, pauses
  (configurable, default 900 ms), then speaks the Chinese command.
- **Audio routing modes** — Auto / Simultaneous / Pause-all, so Duma speaks
  from the phone speaker (where the car can hear it) while music keeps
  playing through the car. Pause-all is the universal fallback for phones
  without per-app audio routing.
- **Manual backups, same pipeline**
  - Tap-a-command buttons
  - Tap-to-talk (no wake word)
  - Type a command
  - Test controls: wake-phrase-only test, pause-length slider
  - Notification Talk / Stop buttons

## Setup

1. Install the APK, open Duma, allow microphone and notifications.
2. Tap **Download voice model** (internet needed once).
3. Tap **Allow unrestricted battery** and approve — Samsung otherwise tends
   to kill the listening service.
4. Make sure a Chinese TTS voice is installed
   (Settings → Text-to-speech → Google TTS → Chinese). Duma logs a clear
   error if it is missing.
5. In the car, test in this order:
   1. **Buttons** — proves the car hears the phone speaker and reacts.
   2. **Tap-to-talk** — proves English recognition and command matching.
   3. **“Hey Duma” with phone locked** — the full hands-free path.
6. Tap **Start listening**, lock the phone, drive.

On Samsung, *Separate app sound* (Duma → Phone) gives the cleanest result:
music stays on car Bluetooth while Duma speaks from the phone.

## How it works

- A foreground microphone service runs the offline Vosk recogniser with a
  small grammar around “hey duma”.
- After the wake word, a 6-second listening window captures the command;
  the transcript is matched against a fixed dictionary of car commands
  with fuzzy keyword matching.
- Chinese TTS is rendered and played on the phone speaker. The microphone
  is paused while Duma speaks so it does not hear itself, then wake
  listening resumes automatically.

## Known limitations

- “Duma” can be out-of-vocabulary for the small English model; the wake
  grammar includes phonetic approximations, and the in-app log shows what
  was heard so variants can be tuned.
- Continuous offline recognition uses more battery than hardware wake
  words. Intended for driving, ideally while charging.
- Some phones aggressively kill background services; the persistent
  notification disappearing is the tell.
- If a car filters out speaker output, it may not hear the Chinese — the
  button test reveals this immediately.

## Build

Requirements: JDK 17, Gradle 8.7, Android SDK 35.

```bash
gradle :app:assembleDebug
```

Or use the GitHub Actions workflow
[`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml),
which builds the APK as the `duma-apk` artifact.

Package `com.naomi.duma` · minSdk 26 · targetSdk 35 · Kotlin.

## Version history

- **v0.1.5** — Audio route modes Auto / Simultaneous / Pause-all with
  call-active guard; Auto learns Pause-all when output routes to Bluetooth.
- **v0.1.2** — Stronger phone-speaker routing via communication device.
- **v0.1.1** — Separated audio: Duma on phone speaker, music on car
  Bluetooth (car test proved the car hears the phone speaker, not Bluetooth).
- **v0.1.0** — First release: wake word, command dictionary, Chinese TTS,
  manual backups.

## Safety

Duma is a personal project, not affiliated with GAC Aion. Start it before
driving; do not type or read the screen while driving. Test commands while
parked first.
