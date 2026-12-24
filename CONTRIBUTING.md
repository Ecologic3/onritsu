# Contributing to Onritsu

## Before You Start

1. Read [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), and [docs/UI.md](docs/UI.md) before you change the interface.
2. **No downloaders:** Pull requests that add code for downloading from streaming services are not accepted. Such importers belong in a separate service, see the protocol in [docs/SELF_HOSTING.md](docs/SELF_HOSTING.md#external-http-sidecar-importer-protocol).
3. **Dependencies:** Keep all third-party library dependencies permissively licensed (MIT, Apache-2.0, BSD, ISC, MPL-2.0). `.github/deny.toml` enforces this for Rust and lists the few named exceptions.
4. **Web and Android:** Keep API behavior and shared features the same in `web/` and `android/`. The intended differences are in the [README](README.md#web-and-android).
5. **CLA:** External contributions are accepted under [CLA.md](CLA.md).

## Checks

CI runs all of these, `cargo deny` only when dependencies change and once a week. The Rust tests need `ffmpeg`.

```bash
# Repository
./scripts/check-firewall.sh
shellcheck scripts/*.sh docker/*.sh
python3 scripts/check-site.py
python3 -m unittest discover -s scripts/tests

# Web
npm --prefix web ci
npm --prefix web run check
npm --prefix web test
npm --prefix web run build

# Rust (core, core-ffi, server), after the web build
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
cargo deny --config .github/deny.toml check

# Android: JDK 17, SDK, NDK 29.0.14206865, cargo-ndk and the Rust Android targets
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
./scripts/build-android-ffi.sh
cd android && ./gradlew :app:lintRelease :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease && cd ..

# Docker
docker build -f docker/Dockerfile -t onritsu:local .
./docker/smoke-test.sh onritsu:local
```

## Releases

Push a tag `vMAJOR.MINOR.PATCH`, or `-alpha.N`, `-beta.N`, `-rc.N` for a prerelease. The version in the server, the Docker image and the Android app comes from the tag. The workflow stops before it publishes anything if a check fails or an Android signing secret is missing. Only stable versions become `latest`.
