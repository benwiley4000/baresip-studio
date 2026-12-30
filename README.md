# Baresip 4 Flip

A calls-only SIP client for Android keypad phones (240×320, no touch needed), forked from
[Baresip Studio](https://github.com/juha-h/baresip-studio). Same BSD license (see LICENSE).

## Build

1. In Android Studio install the NDK version named in `app/build.gradle.kts`, and CMake 3.31.6.
2. Once: `./build-native-macos.sh` (builds the native libraries; takes a while).
3. Open the project in Android Studio and run.

## Keys

| Key | Action |
| --- | --- |
| Left / Right | Change tab |
| Up / Down, OK | Move and select |
| Call | Call or answer |
| Back / Clear | Delete a digit (hold: all); leave when empty |
| Hold 0 (dialer) | + |
| End (call screen) | End or reject the call |
| Camera (incoming call) | End or reject as spam (SIP 607) |

There is no notification outside calls once the app is exempt from battery optimization
(Settings tab). Without the exemption a status notification is needed to keep running.

With "Run in background" off, the app still registers briefly about every 15 minutes to check
for new voicemail (Settings: "Check voicemail when off").
