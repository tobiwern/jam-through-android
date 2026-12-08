# Jam Through Android

Jam Through is a lightweight Android app that routes the signal from a microphone or USB audio
interface directly to your headphones (input monitoring), so you can hear what you play in real
time. It is the Android counterpart of the macOS app Jam Through.

## Why

Bass and guitar players want to be able to plug their instrument into a phone's or tablet's audio
input and play along to music while practicing. Android does not route the input signal to the
output, in order to avoid feedback loops, so the player cannot hear the instrument, and the system
provides no setting to enable it.

This app closes that gap. It plays the input signal through the selected output device alongside
the system's audio, with independent level controls for the instrument and for the overall output.

<img src="docs/screenshot.png" alt="Jam Through on Android" width="320">

## How it works

The audio path is native and mirrors the macOS app (`MonitorEngine`):

- [Oboe](https://github.com/google/oboe) opens a low-latency, exclusive-mode **input** stream
  (unprocessed preset, mono) and a low-latency **output** stream (stereo),
- the output callback pulls the captured samples out of the input stream, applies the input
  gain and a soft limiter (boosted peaks bend towards full scale instead of clipping hard) and
  duplicates the mono signal to both channels,
- a small FIFO absorbs the clock difference between the two devices; if it grows, the oldest
  samples are dropped so latency stays low.

Both streams run at 48 kHz with a two-burst output buffer. Latency depends on the device; USB
audio interfaces and devices with AAudio MMAP support do best.

The UI is a single screen with the same controls as the menu on the Mac. A foreground service
keeps the process alive, so monitoring continues with the screen off and the app can react when a
USB device is plugged in.

## Use

Build and install with a device connected (USB debugging on):

```bash
./gradlew installDebug      # or open the folder in Android Studio and run it
```

`./gradlew assembleDebug` only builds `app/build/outputs/apk/debug/app-debug.apk`.

Open the app, allow microphone access and notifications, then:

- **Monitor Input** – switch, off by default. It switches on automatically when a USB audio
  device is plugged in and off when it is unplugged (also checked when the service starts); you
  can still toggle it by hand in between.
- **Input Device / Output Device** – default is "System Default"; pick a specific device to use it.
- **Input Level** – gain of the monitored signal only; 1.0 is unchanged, up to 4× (+12 dB).
- **Output Level** – the media volume, which scales everything going to the output (music and
  instrument). It follows the hardware volume keys. The chosen level is remembered and put back
  when a USB audio device appears, because USB devices often come up at a different volume.
- **Quit** – stops monitoring and the service (the notification has the same action).

Use headphones. With the built-in microphone and speaker you will get feedback.

## Requirements

Android 8.0 (API 26) or newer. To build: JDK 17, the Android SDK (platform 36, NDK 27, CMake
3.22.1); `local.properties` must point to the SDK (`sdk.dir=...`). If JDK 17 is installed via
Homebrew on macOS but Java isn't found, set `JAVA_HOME` before running Gradle:

```bash
export JAVA_HOME="$(brew --prefix openjdk@17)/libexec/openjdk.jdk/Contents/Home"
export PATH="$JAVA_HOME/bin:$PATH"
```

## Differences from the macOS app

- Output Level is always the system media volume; there is no software volume path because
  Android does not let an app capture and re-play other apps' audio in general.
- No "Launch at Login": Android does not allow a microphone foreground service to start from the
  background, so open the app once after boot; the service then follows USB plug/unplug.

## Not done

- No level meter, no latency measurement or tuning UI.
- Tested on one Android phone only; behaviour and latency vary between devices.
