<p align="center">
  <img src="assets/ember-airreceiver-banner.svg" width="100%" alt="Ember AirReceiver" />
</p>

<h1 align="center">Put your screen on the TV</h1>

<p align="center">
  Screen mirroring, music and local media for Google TV, Android TV and Fire TV.
</p>

<p align="center">
  <a href="https://github.com/PrimeN/Ember-AirReceiver/actions/workflows/android.yml?query=branch%3Abeta"><img src="https://github.com/PrimeN/Ember-AirReceiver/actions/workflows/android.yml/badge.svg?branch=beta" alt="Beta build status" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-ff9d48" alt="Apache 2.0 license" /></a>
</p>

<p align="center">
  <a href="#install">Install</a> ·
  <a href="#features">Features</a> ·
  <a href="#screenshots">Screenshots</a> ·
  <a href="#build">Build</a> ·
  <a href="PRIVACY.md">Privacy</a> ·
  <a href="https://github.com/PrimeN/Ember-AirReceiver/issues">Report an issue</a>
</p>

## Features

| Feature | What you can do |
| --- | --- |
| AirPlay | Mirror an iPhone, iPad or Mac, play supported audio or media URLs, and view shared photos. |
| Wireless display | Mirror from compatible Miracast senders on TVs with Wi-Fi Direct and the required device permissions. |
| DLNA | Play media from a DLNA controller or browse local media libraries from Home. |
| Cast Connect | Receive supported Cast sessions on Google TV builds configured with a registered Cast application ID. |
| Receiver controls | Start or stop each available receiver from its Home tile and choose whether to start receivers when Ember opens. |
| Playback settings | Configure AirPlay PINs, sender handoff, fullscreen and audio approval, picture safe area, mirroring resolution and maximum FPS. |

Mirroring and discovery depend on the sender, TV hardware and network. Protected AirPlay video is unsupported. AirPlay 2 buffered audio supports compatible stereo AAC-LC and 16-bit ALAC senders using the TV’s local playback clock. Cast Connect is available in Google TV builds with a registered receiver ID.

## Screenshots

| Home | Settings |
| --- | --- |
| ![Ember Home showing independent AirPlay, Miracast, Cast and DLNA tiles](docs/screenshots/home.png) | ![Ember Settings showing display preferences and protocol switches](docs/screenshots/settings.png) |

<details>
  <summary>Diagnostics</summary>

  ![Ember Diagnostics showing receiver states, ports and the self-test section](docs/screenshots/diagnostics.png)
</details>

Captured from the Fire TV variant running in an Android TV emulator. Receiver
availability depends on device support and permissions.

## Install

Open a successful [beta build](https://github.com/PrimeN/Ember-AirReceiver/actions/workflows/android.yml?query=branch%3Abeta)
and download the artifact for your TV. Unzip the artifact and install its APK.

| TV | Minimum version | Artifact |
| --- | --- | --- |
| Google TV or Android TV | Android 10 | `Ember-AirReceiver-GoogleTV-<version>.apk` |
| Fire TV | Android 7.1 | `Ember-AirReceiver-FireTV-<version>.apk` |

1. Open Ember on your TV and use the Home tiles to enable the receivers you want.
2. Connect the sender and TV to the same local network for AirPlay or DLNA. On a
   compatible Miracast sender, open its wireless display menu.
3. Select the receiver name shown in Ember. For local DLNA libraries, turn on
   the DLNA tile and select **Browse media libraries** on Home.

Use DLNA on a network where you trust the controllers. A controller can supply
HTTP or HTTPS media URLs, including addresses hosted elsewhere on your local
network. You can turn DLNA off from its Home tile when you do not need it.

## Build

Install JDK 17, Android SDK platform 35, Build Tools 35.0.0, NDK 28.2.13676358,
and CMake 3.22.1.

```sh
./gradlew :test-runner:test :app:assembleGoogletvDebug :app:assembleFiretvDebug
```

Gradle writes APKs under `app/build/outputs/apk/`. To enable Cast Connect in a
Google TV build, provide a registered ID through `AIRRECEIVER_CAST_APP_ID` or
the `airreceiver.castAppId` Gradle property.

On GitHub, **Build APKs** automatically uploads a signed release APK for each TV flavor on `beta` and `main`. The workflow can also be run manually from either branch. Configure `EMBER_KEYSTORE_BASE64`, `EMBER_KEYSTORE_PASSWORD`, `EMBER_KEY_ALIAS`, and `EMBER_KEY_PASSWORD` in Actions secrets. For Cast Connect, register Ember's Google TV receiver for package `app.ember.airreceiver` and set the registered application ID in the `AIRRECEIVER_CAST_APP_ID` Actions repository variable. Follow the registered sender setup for compatibility testing. [Cast Connect receiver setup](https://developers.google.com/cast/docs/android_tv_receiver)

[License](LICENSE) · [Privacy policy](PRIVACY.md)
