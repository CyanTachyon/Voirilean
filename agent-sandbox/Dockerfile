FROM debian:bookworm-slim

ENV DEBIAN_FRONTEND=noninteractive

RUN apt-get update && apt-get install -y --no-install-recommends \
      bash coreutils ca-certificates curl jq ripgrep git poppler-utils \
      python3 python3-pip \
    && pip3 install --no-cache-dir --break-system-packages pymupdf pillow sympy \
    && rm -rf /var/lib/apt/lists/* \
    && useradd -m -u 1000 -s /bin/bash sandbox \
    && mkdir -p /workspace /run/vl-bridge \
    && chown -R sandbox:sandbox /workspace

USER sandbox
WORKDIR /workspace
