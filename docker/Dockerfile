# Stage 1: Build Svelte 5 Web PWA
FROM node:22-alpine AS web-builder
WORKDIR /src/web
COPY web/package.json web/package-lock.json* ./
RUN npm ci || npm install
COPY web/ ./
RUN npm run build

# Stage 2: Build Rust server binary (embedding web/dist)
FROM rust:1-bookworm AS rust-builder
WORKDIR /src
COPY Cargo.toml Cargo.lock* ./
COPY crates/ ./crates/
COPY --from=web-builder /src/web/dist ./web/dist
RUN cargo build --release -p onritsu-server

# Stage 3: Minimal runtime image
FROM debian:bookworm-slim
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates ffmpeg \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=rust-builder /src/target/release/onritsu-server /usr/local/bin/onritsu-server
ENV ONRITSU_BIND=0.0.0.0:8080 \
    ONRITSU_DATA_DIR=/data
VOLUME ["/data", "/music"]
EXPOSE 8080
ENTRYPOINT ["/usr/local/bin/onritsu-server"]
