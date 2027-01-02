# syntax=docker/dockerfile:1

# Build from the repository root:
#   docker build -f crates/seton-relay/Dockerfile -t seton-relay:latest .

FROM rust:1.88-slim-bookworm AS builder

WORKDIR /src

# Copy workspace manifests and crate sources needed to build seton-relay.
COPY Cargo.toml Cargo.lock ./
COPY crates/seton-relay ./crates/seton-relay
COPY crates/seton-core/Cargo.toml ./crates/seton-core/Cargo.toml
COPY crates/seton/Cargo.toml ./crates/seton/Cargo.toml
COPY crates/seton-mobile/Cargo.toml ./crates/seton-mobile/Cargo.toml

# Provide minimal stubs for sibling workspace members so Cargo resolves the workspace
# without pulling desktop/mobile sources into the relay build context.
RUN mkdir -p crates/seton-core/src crates/seton/src crates/seton-mobile/src \
    && touch crates/seton-core/src/lib.rs crates/seton/src/main.rs crates/seton-mobile/src/lib.rs \
    && cargo build --release --locked -p seton-relay \
    && strip /src/target/release/seton-relay

FROM debian:bookworm-slim AS runtime

RUN useradd --system --uid 10001 --home-dir /data --create-home --shell /usr/sbin/nologin seton \
    && mkdir -p /data \
    && chown seton:seton /data

COPY --from=builder /src/target/release/seton-relay /usr/local/bin/seton-relay

USER seton:seton
WORKDIR /data
VOLUME ["/data"]

ENV SETON_RELAY_LISTEN=0.0.0.0:8080
ENV SETON_RELAY_DATA_DIR=/data
ENV SETON_RELAY_TRUST_PROXY_HEADERS=true

EXPOSE 8080

ENTRYPOINT ["/usr/local/bin/seton-relay"]
