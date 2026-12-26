# Stage 1: Svelte web app
FROM node:22-alpine@sha256:83d923b3c7447fd998cbada9d918d67f64efc7375a104f4ce681f0e8cd496400 AS web-builder
WORKDIR /src/web
COPY web/package.json web/package-lock.json ./
RUN npm ci
COPY web/ ./
RUN npm run build

# Stage 2: Rust server binary with web/dist embedded
FROM rust:1-bookworm@sha256:ee8a3230f0354f37138a93947f3e75893448215e160623e125340aa2da114b1d AS rust-builder
ARG CARGO_BUILD_JOBS
ENV CARGO_PROFILE_RELEASE_STRIP=symbols
WORKDIR /src
# Dependencies build against empty sources first, so this layer only changes with the manifests.
COPY Cargo.toml Cargo.lock ./
COPY crates/core/Cargo.toml ./crates/core/
COPY crates/core-ffi/Cargo.toml ./crates/core-ffi/
COPY crates/server/Cargo.toml ./crates/server/
RUN mkdir -p crates/core/src crates/core-ffi/src crates/server/src \
    && touch crates/core/src/lib.rs crates/core-ffi/src/lib.rs crates/server/src/lib.rs \
    && echo 'fn main() {}' > crates/server/src/main.rs \
    && cargo build --release --locked -p onritsu-server \
    && rm -rf crates
COPY crates/ ./crates/
COPY --from=web-builder /src/web/dist ./web/dist
COPY --from=web-builder /src/web/node_modules/svelte ./web/node_modules/svelte
COPY --from=web-builder /src/web/node_modules/esm-env ./web/node_modules/esm-env
COPY scripts/licenses.py scripts/apache-2.0.txt ./scripts/
# Set for releases, which update themselves. See crates/server/src/update.rs.
ARG ONRITSU_UPDATES_FROM
RUN find crates -name '*.rs' -exec touch {} + \
    && cargo build --release --locked -p onritsu-server \
    && python3 scripts/licenses.py server > THIRD_PARTY_LICENSES

# Stage 3: Runtime image
FROM debian:bookworm-slim@sha256:8fc23199a66929a35c183c2592c022cd5a99f07fd512fc0e1b9cee4b7329fe2c
LABEL org.opencontainers.image.source="https://github.com/Ecologic3/onritsu" \
      org.opencontainers.image.licenses="AGPL-3.0-or-later"
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates ffmpeg \
    && rm -rf /var/lib/apt/lists/* /var/log/apt /var/log/dpkg.log /var/cache/ldconfig/aux-cache \
    && mkdir /data /music \
    && chown 1000:1000 /data /music
COPY docker/entrypoint.sh docker/healthcheck.sh /usr/local/lib/onritsu/
COPY --from=rust-builder /src/target/release/onritsu-server /usr/local/bin/onritsu-server
COPY --from=rust-builder /src/THIRD_PARTY_LICENSES /usr/local/share/doc/onritsu/
ENV ONRITSU_BIND=0.0.0.0:8080 \
    ONRITSU_DATA_DIR=/data
VOLUME ["/data", "/music"]
EXPOSE 8080
USER 1000:1000
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
    CMD ["/usr/local/lib/onritsu/healthcheck.sh"]
ENTRYPOINT ["/usr/local/lib/onritsu/entrypoint.sh"]
