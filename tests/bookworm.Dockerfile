# Both Linux packages link against Debian 12. CI supplies the pinned Rust
# toolchain and the locked Cargo registry separately, without network access.
FROM debian:bookworm-slim@sha256:8fc23199a66929a35c183c2592c022cd5a99f07fd512fc0e1b9cee4b7329fe2c
RUN apt-get -o Acquire::Retries=3 update && \
    apt-get -o Acquire::Retries=3 install --no-install-recommends -y \
      build-essential cmake pkg-config ca-certificates python3 libatomic1 libssl-dev zlib1g-dev git && \
    rm -rf /var/lib/apt/lists/*
ENV LANG=C.UTF-8 HOME=/tmp PATH="/opt/rust/bin:${PATH}"
WORKDIR /suite
