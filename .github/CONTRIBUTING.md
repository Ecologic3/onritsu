# Contributing to Onritsu

## Before You Start

1. Read [docs/ARCHITECTURE.md](../docs/ARCHITECTURE.md).
2. **No downloaders:** Pull requests that add code for downloading from streaming services are not accepted. Such importers belong in a separate service, see the protocol in [docs/SELF_HOSTING.md](../docs/SELF_HOSTING.md#external-http-sidecar-importer-protocol).
3. **Dependencies:** Keep all third-party library dependencies permissively licensed (MIT, Apache-2.0, BSD, ISC, MPL-2.0). `.github/deny.toml` enforces this for Rust and lists the few named exceptions.
4. **Web and Android:** Keep API behavior, shared features and the interface the same in `web/` and `android/`. The intended differences are in the [README](../README.md#web-and-android).
5. **CLA:** External contributions are accepted under the [agreement](#onritsu-contributor-license-agreement-cla) below.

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

Push a tag `vMAJOR.MINOR.PATCH`, or `-alpha.N`, `-beta.N`, `-rc.N` for a prerelease. The version comes from the tag. The workflow stops before it publishes anything if a check fails or a secret is missing. Only stable versions become `latest` and reach Google Play.

A release here has the notes, and the bundle goes to Google Play. It has no server. The setups for Windows, Linux and Docker and the APK are built from the same tag in another repository when `SETUPS_ELSEWHERE` is set. Without that variable, as in a fork, the APK is built here and attached to the release.

| Setting of the repository | |
| --- | --- |
| Secrets `PLAY_KEYSTORE_B64`, `PLAY_KEYSTORE_PASSWORD` | Upload key for Google Play, alias `onritsu` |
| Secrets `ANDROID_KEYSTORE_B64`, `ANDROID_KEYSTORE_PASSWORD` | Key for the APK, alias `onritsu`. Only without `SETUPS_ELSEWHERE` |
| Variable `PLAY_TRACK`, secret `PLAY_SERVICE_ACCOUNT` | Uploads the bundle to this track, for example `alpha` or `production`. Without them it only stays with the workflow run |
| Variable `SETUPS_ELSEWHERE`, secrets `APK_REPOSITORY`, `APK_DEPLOY_KEY` | Any value, the repository that builds the setups and the APK, and a key that may push to it. The same tag is pushed there |

## Onritsu Contributor License Agreement (CLA)

Thank you for contributing to **Onritsu** (`Ecologic3/onritsu`).

Onritsu is licensed under the **GNU Affero General Public License v3.0 or later (AGPL-3.0-or-later)**. To protect the project from closed-source and unauthorized SaaS clones while allowing the project maintainer (Adam Spaček) to distribute official builds on app stores (such as Google Play) and optionally operate official hosted services, external contributions are accepted under the following terms:

1. **Copyright Ownership:** You retain full copyright ownership of your contributions.
2. **License Grant:** By submitting a pull request, patch, or other contribution to this repository, you grant the Onritsu project maintainer a perpetual, worldwide, non-exclusive, royalty-free, irrevocable copyright and patent license to reproduce, prepare derivative works of, publicly display, publicly perform, sublicense, and distribute your contribution under the AGPL-3.0-or-later license and under alternative commercial/distribution terms for official Onritsu releases.
3. **Original Work:** You represent that your contribution is your original work (or that you have the right to submit it under these terms) and does not knowingly infringe third-party rights or introduce incompatible copyleft/proprietary dependencies without maintainer approval.
4. **Trademark:** Nothing in this agreement grants rights to use the "Onritsu" name, logo, or official branding for competing distributions or services.
