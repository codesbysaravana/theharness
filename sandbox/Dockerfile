# Sandbox image for theharness
#
# The agent gets one container per run. `alpine:latest` could run `sh` and nothing else, which made
# `run_command` useless for real work, so this image carries the tools a coding run actually reaches
# for. Build it before the first run:
#
#   docker build -t theharness-sandbox:latest sandbox/
#
# Node and Python come from Debian bookworm (Node 18, Python 3.11). If a run needs newer, install it
# in the workspace instead of rebuilding this image.
FROM debian:bookworm-slim

ARG DEBIAN_FRONTEND=noninteractive

RUN apt-get update && apt-get install -y --no-install-recommends \
        bash \
        ca-certificates \
        curl \
        git \
        jq \
        less \
        nano \
        openssh-client \
        procps \
        ripgrep \
        unzip \
        xz-utils \
        build-essential \
        python3 \
        python3-pip \
        python3-venv \
        nodejs \
        npm \
    && rm -rf /var/lib/apt/lists/*

# uid 1000 matches the usual first user on a Linux host, so files the agent writes into the mounted
# workspace stay editable outside the container. The harness drops every capability and runs this
# image as-is; there is no root inside it.
RUN useradd --create-home --uid 1000 --shell /bin/bash agent \
    && mkdir -p /workspace \
    && chown agent:agent /workspace

USER agent
WORKDIR /workspace
ENV HOME=/home/agent

CMD ["sleep", "infinity"]
