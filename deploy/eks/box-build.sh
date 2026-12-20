#!/usr/bin/env bash
# Runs on the box: builds the app and auth images from the committed tree of /srv/theharness and
# pushes them to ECR. Building from `git archive` keeps .env and every untracked file out of the images.
#   sudo bash box-build.sh [<dir holding Dockerfile and .dockerignore to use instead of the committed ones>]
# Both images build from files the archive already carries at the paths their Dockerfiles expect:
# Dockerfile and .dockerignore at the root, authentication/Dockerfile and authentication/.dockerignore for
# the auth image. Nothing has to be renamed on the way in.
set -euo pipefail
IN=${1:-}
REPO=/srv/theharness
REG=021461613547.dkr.ecr.ap-south-1.amazonaws.com
TAG=$(git -c safe.directory=$REPO -C $REPO rev-parse --short HEAD)

SRC=$(mktemp -d)
trap 'rm -rf "$SRC"' EXIT
git -c safe.directory=$REPO -C $REPO archive HEAD | tar -x -C "$SRC"
if [ -n "$IN" ]; then
  cp "$IN/Dockerfile" "$IN/.dockerignore" "$SRC/"
fi

# A repository that has never been created is the one failure this script cannot retry its way out of:
# the image builds, then the push is refused. Create it on first use.
for svc in app auth sandbox; do
  aws ecr describe-repositories --region ap-south-1 --repository-names "theharness/$svc" >/dev/null 2>&1 \
    || aws ecr create-repository --region ap-south-1 --repository-name "theharness/$svc" \
         --image-scanning-configuration scanOnPush=false >/dev/null
done

aws ecr get-login-password --region ap-south-1 | docker login --username AWS --password-stdin "$REG"

# app and auth are the services; sandbox is the image every sandbox pod runs, and with the
# Kubernetes backend the cluster pulls it from ECR instead of building it on the box.
for svc in app auth sandbox; do
  ctx=$SRC; [ "$svc" = auth ] && ctx=$SRC/authentication; [ "$svc" = sandbox ] && ctx=$SRC/sandbox
  echo "== build $svc:$TAG"
  docker build -q -t "$REG/theharness/$svc:$TAG" -t "$REG/theharness/$svc:latest" "$ctx"
  docker push -q "$REG/theharness/$svc:$TAG"
  docker push -q "$REG/theharness/$svc:latest"
done
docker image prune -f >/dev/null
docker logout "$REG" >/dev/null
echo "PUSHED tag $TAG"
