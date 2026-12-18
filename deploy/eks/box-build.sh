#!/usr/bin/env bash
# Runs on the box: builds the app and auth images from the committed tree of /srv/theharness and
# pushes them to ECR. Building from `git archive` keeps .env and every untracked file out of the images.
#   sudo bash box-build.sh <dir holding Dockerfile, .dockerignore, auth.Dockerfile, auth.dockerignore>
set -euo pipefail
IN=${1:-/tmp/theharness-build}
REPO=/srv/theharness
REG=021461613547.dkr.ecr.ap-south-1.amazonaws.com
TAG=$(git -c safe.directory=$REPO -C $REPO rev-parse --short HEAD)

SRC=$(mktemp -d)
trap 'rm -rf "$SRC"' EXIT
git -c safe.directory=$REPO -C $REPO archive HEAD | tar -x -C "$SRC"
cp "$IN/Dockerfile" "$IN/.dockerignore" "$SRC/"
cp "$IN/auth.Dockerfile" "$SRC/authentication/Dockerfile"
cp "$IN/auth.dockerignore" "$SRC/authentication/.dockerignore"

aws ecr get-login-password --region ap-south-1 | docker login --username AWS --password-stdin "$REG"

for svc in app auth; do
  ctx=$SRC; [ "$svc" = auth ] && ctx=$SRC/authentication
  echo "== build $svc:$TAG"
  docker build -q -t "$REG/theharness/$svc:$TAG" -t "$REG/theharness/$svc:latest" "$ctx"
  docker push -q "$REG/theharness/$svc:$TAG"
  docker push -q "$REG/theharness/$svc:latest"
done
docker image prune -f >/dev/null
docker logout "$REG" >/dev/null
echo "PUSHED tag $TAG"
