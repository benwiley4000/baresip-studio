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
