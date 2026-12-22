# Onritsu Privacy Policy

**Last updated:** 2026-12-22

Onritsu is an open-source, local-first music player and optional self-hosted music server client.

## Data We Collect

**None.** Onritsu contains no analytics, no telemetry, no crash-reporting SDKs, no advertising SDKs, and no third-party tracking. The Onritsu project does not operate a central server and never receives your personal data, listening history, or library metadata.

## Local-Only (Standalone) Mode

When used without connecting a server:
- All audio files, metadata, playlists, favorites, and listening statistics are stored strictly on your device.
- Onritsu makes zero network requests unless you explicitly enable optional online lyrics lookup.

## Self-Hosted Server Mode (Optional)

If you choose to connect the Android app or Web client to a self-hosted Onritsu server:
- Your credentials, session token (encrypted on Android using Android Keystore AES-GCM), playlists, favorites, and playback history are sent exclusively to the server URL you enter.
- That server is operated by you (or the administrator who invited you) and is governed by their policies, not ours.

## Optional Online Lyrics (LRCLIB)

Online lyrics lookup via [LRCLIB](https://lrclib.net) is **off by default**. If you explicitly enable it in the Lyrics tab, track metadata (title, artist, album, duration) is sent to `lrclib.net` only when no local `.lrc` or `.txt` lyrics file exists.

## Permissions (Android)

- **Audio files (`READ_MEDIA_AUDIO` / `READ_EXTERNAL_STORAGE`)**: Used strictly to scan and play audio files stored on your device.
- **Foreground service (`FOREGROUND_SERVICE_MEDIA_PLAYBACK`) & notifications (`POST_NOTIFICATIONS`)**: Used strictly for background playback and lock-screen media controls.
- **Network (`INTERNET`)**: Used only when connecting to a self-hosted server you configure or when you opt into LRCLIB lyrics lookup.

## Contact

Questions or privacy requests can be opened on the [Onritsu repository](https://github.com/Ecologic3/onritsu/issues).
