# MYMIC-APP

Android application that turns an Android phone into a wireless microphone for MYMIC Receiver on Windows.

## Features

- Captures microphone audio as 48 kHz, signed PCM 16-bit, mono or stereo.
- Discovers MYMIC Receiver on active Wi-Fi IPv4 networks and connects to TCP port `47832`.
- Binds each probe and client socket to the corresponding Android Wi-Fi `Network`, so local-LAN microphone traffic can bypass the device's default VPN route when the VPN and Wi-Fi policy permit it.
- Keeps one TCP session open while switching between mono and stereo. Only the local `AudioRecord` capture format is recreated; a channel-layout control frame updates the running Receiver session.
- Runs microphone capture in a foreground service and reports connection state in the application.
- Uses a stable installation identity so the Receiver can distinguish multiple phones.

## Requirements

- Windows, macOS or Linux with Android Studio or the Android command-line build tools.
- JDK 17 or newer supported by the configured Android Gradle Plugin.
- Android 8.0 (API 26) or newer.
- Android SDK Platform 37.
- Gradle Wrapper included in this repository (Gradle 9.7.1).
- The shared `neoui` and `flags` modules from [SHARED-APP](https://github.com/rokkystudio/SHARED-APP).

### Shared modules

This project uses the shared UI modules from the sibling `SHARED-APP` checkout. Keep the repositories side by side:

```text
PROJECTS/
├── MYMIC-APP/
└── SHARED-APP/
    ├── flags/
    └── neoui/
```

Clone both repositories into the same parent directory:

```powershell
git clone https://github.com/rokkystudio/SHARED-APP.git
git clone https://github.com/rokkystudio/MYMIC-APP.git
```

The Gradle settings resolve the shared modules through `../SHARED-APP/flags` and `../SHARED-APP/neoui`. The shared repository must be checked out before building MYMIC-APP.

## Build

From the repository root:

```powershell
.\gradlew.bat :app:assembleDebug
```

The debug APK is created at:

```text
app/build/outputs/apk/debug/app-debug.apk
```

To build from Android Studio, open this repository as an existing Gradle project and use the included Gradle Wrapper.

## Android permissions

The application declares these platform permissions:

- `RECORD_AUDIO` for microphone capture.
- `INTERNET` and `ACCESS_NETWORK_STATE` for local network discovery and TCP audio streaming.
- `ACCESS_LOCAL_NETWORK` for local-device discovery on Android versions that enforce the permission.
- `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_MICROPHONE` for persistent microphone capture.
- `POST_NOTIFICATIONS` for the microphone service notification.

Grant microphone and local-network access when Android requests them. The application does not disable, reconfigure or take ownership of the user's VPN.

## Connect to MYMIC Receiver

1. Connect the Windows PC and Android phone to the same Wi-Fi network.
2. Start [MYMIC-WIN](https://github.com/rokkystudio/MYMIC-WIN) on Windows.
3. Allow the Receiver through Windows Defender Firewall on private networks.
4. Grant microphone permission and start the microphone in this application.
5. The phone discovers the Receiver and connects automatically.
6. Select the phone in the Receiver window to route its sound to the Windows virtual microphone.

The Wi-Fi access point must allow clients to communicate with each other. Guest Wi-Fi and client-isolation settings can block local connections.

## Stream protocol

The Android client connects to TCP port `47832`. The Receiver first sends the 8-byte greeting `MYMICSV1`.

The client then sends:

1. A 4-byte little-endian JSON payload length.
2. The UTF-8 phone identity JSON (`MYMIC_HELLO_001`, stable device ID and device name).
3. A 16-byte audio header containing `MYMIC003`, sample rate (48000), initial channel count (1 or 2) and sample depth (16 bits).

After the handshake, each stream frame contains a 1-byte type, a 4-byte little-endian payload length and its payload:

| Type | Payload |
| --- | --- |
| `0x01` | Interleaved signed PCM16 audio samples, using the current channel layout. |
| `0x02` | One-byte channel count (1 or 2), applied without closing the TCP session. |

The Receiver also accepts legacy `MYMIC002` clients that send unframed PCM16 audio.

## Project structure

- `app/` — Android application sources, resources and manifest.
- `gradle/` — version catalog and Gradle Wrapper files.
- `settings.gradle.kts` — Android module and shared-module configuration.

## Related repositories

- [MYMIC-WIN](https://github.com/rokkystudio/MYMIC-WIN) — Windows TCP Receiver and virtual microphone output.
- [SHARED-APP](https://github.com/rokkystudio/SHARED-APP) — shared Android UI modules used by this application.
