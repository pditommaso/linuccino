#!/bin/bash
# Builds the agent images in images/, for amd64 and arm64, and with --push publishes those the registry does not have yet.
# usage: scripts/images.sh [--push] [--no-latest] [--force] [fx] [pi]
#   --push   push to $REGISTRY, which needs a docker login; an image already there is not built again
#   --no-latest  push only the tag with the hash, for a branch: see below
#   --force  build even so, to take updates of the base image
# An image is known by its agent's version and a hash of its directory and platforms, such as 0.0.21-3f9c2ab41d07. The tags
# VERSION and latest follow the last one pushed.
set -euo pipefail
cd "$(dirname "$0")/.."
REGISTRY=${REGISTRY:-ghcr.io/pditommaso}
platforms='linux/amd64 linux/arm64'
push= force= latest=1 names=
for a in "$@"; do
  case $a in
    --push) push=1 ;;
    --force) force=1 ;;
    --no-latest) latest= ;;
    -*) sed -n '2,8s/^# //p' "$0"; exit 2 ;;
    *) [ -f "images/$a/Dockerfile" ] || { echo "no such image: $a" >&2; exit 2; }; names="$names $a" ;;
  esac
done

for name in ${names:-fx pi}; do
  dir=images/$name image=$REGISTRY/linuccino-$name
  version=$(sed -n 's/^ARG VERSION=//p' "$dir/Dockerfile")
  hash=$(cd "$dir" && (echo "$platforms"; find . -type f ! -name '.*' | LC_ALL=C sort | xargs shasum -a 256) | shasum -a 256 | cut -c1-12)
  tag=$version-$hash

  if [ -n "$push" ] && [ -z "$force" ] && docker buildx imagetools inspect "$image:$tag" >/dev/null 2>&1; then
    echo "$image:$tag is there already"
  else
    echo "building $image:$tag"
    for p in $platforms; do
      docker buildx build --platform "$p" --provenance=false ${force:+--pull --no-cache} --load -t "linuccino-$name:${p#*/}" "$dir"
      got=$(docker run --rm --platform "$p" "linuccino-$name:${p#*/}" --version)
      [ "$got" = "$version" ] || { echo "$image:$tag for $p says it is version $got" >&2; exit 1; }
    done
    [ -n "$push" ] || continue
    # From the cache of the builds above
    docker buildx build --platform "${platforms// /,}" --provenance=false --push -t "$image:$tag" "$dir"
  fi
  [ -n "$latest" ] || continue
  # Also when nothing was built: a change may have been taken back
  docker buildx imagetools create -t "$image:$version" -t "$image:latest" "$image:$tag"
done
