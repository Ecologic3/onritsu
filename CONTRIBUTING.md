# Contributing to Onritsu

Thanks for helping build **Onritsu (音律)**!

## Before You Start

1. Read [AGENTS.md](AGENTS.md) and [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).
2. **Clean-core rule:** Pull requests adding `yt-dlp`, YouTube/Spotify/platform-specific rippers, or unauthorized media downloaders will be rejected. External importers belong in separate third-party services implementing the open HTTP Sidecar Importer protocol (`docs/SELF_HOSTING.md`).
3. **Dependencies:** Keep all third-party library dependencies permissively licensed (MIT, Apache-2.0, BSD, ISC, MPL-2.0).
4. **Web & Android parity:** User-facing features and API behavior should remain consistent across `web/` and `android/`.
5. **CLA:** External contributions are accepted under [CLA.md](CLA.md).

## Running Checks Locally

```bash
# Web PWA
npm --prefix web ci
npm --prefix web run check
npm --prefix web run build

# Rust workspace (core, core-ffi, server)
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace

# Android app
cd android && ./gradlew :app:testDebugUnitTest :app:assembleDebug
```
