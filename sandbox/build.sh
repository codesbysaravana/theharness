#!/usr/bin/env sh
#
# Builds the sandbox image ahead of time and tags it by the content of sandbox/, so a change to the
# Dockerfile is a new tag and an unchanged one is a no-op. With --save it also writes the tarball the
# harness loads from its local store when the image is missing:
#
#   sandbox/build.sh              build (or reuse) the image for this content
#   sandbox/build.sh --save       build, then save it to $SANDBOX_IMAGE_STORE
#   sandbox/build.sh --print-tag  print the tag this content hashes to
#
# Set DOCKER="sudo docker" when the current user cannot reach the docker socket.
#
set -eu

here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
store=${SANDBOX_IMAGE_STORE:-$HOME/.cache/theharness/images}
name=${SANDBOX_IMAGE_NAME:-theharness-sandbox}
# DOCKER="sudo docker" when this user cannot reach the docker socket directly.
docker_cmd=${DOCKER:-docker}

# The Dockerfile and everything next to it: a changed base image or package list is a new tag.
hash=$(find "$here" -type f -not -name '*.tar' | LC_ALL=C sort | xargs cat 2>/dev/null | sha256sum | cut -c1-12)
tag="$name:$hash"

if [ "${1:-}" = "--print-tag" ]; then
    echo "$tag"
    exit 0
fi

if $docker_cmd image inspect "$tag" >/dev/null 2>&1; then
    echo "sandbox image $tag is already on the box"
else
    echo "building $tag from $here"
    $docker_cmd build -t "$tag" "$here"
fi
$docker_cmd tag "$tag" "$name:latest"

if [ "${1:-}" = "--save" ]; then
    mkdir -p "$store"
    out="$store/${name}_latest.tar"
    echo "saving to $out"
    $docker_cmd save "$name:latest" -o "$out"
fi

echo "$tag"
