#!/usr/bin/env bash
# Runs Gradle for a checkout in a Temurin 21 container with libmpv2, the way CI builds:
#   tools/gradle-in-container.sh --continue :core:test :desktop:test assembleDebug
# Builds from several checkouts on one machine take turns on a lock instead of starving each other.
# MpvTest.playsAGeneratedClipToTheEnd and aSmallVideoIsNotEnlargedToTheCanvas time out here waiting for a frame: the
# container has no GPU. The first does so on a clean main too, and passes in CI.
set -euo pipefail
repo="$(cd "$(dirname "$0")/.." && pwd)"
sdk="${ANDROID_HOME:-$HOME/Android/Sdk}"
cache="${XDG_CACHE_HOME:-$HOME/.cache}"
mkdir -p "$cache/finimal-gradle-container"
# The libraries after libmpv2 are what Skiko loads in the desktop benches.
# The container runs as root for apt-get, so it hands the build output and Gradle home back to the caller at the end,
# also when the build fails. ANDROID_HOME must be set: local.properties alone points at a path the container lacks.
exec flock "$cache/finimal-gradle.lock" docker run --rm \
  -v "$repo:$repo" -w "$repo" \
  -v "$sdk:$sdk:ro" -e ANDROID_HOME="$sdk" \
  -v "$cache/finimal-gradle-container:/gradle-home" -e GRADLE_USER_HOME=/gradle-home \
  -v "$HOME/.gradle/caches:/ro-cache:ro" -e GRADLE_RO_DEP_CACHE=/ro-cache \
  -e OWNER="$(id -u):$(id -g)" \
  eclipse-temurin:21 \
  bash -c 'apt-get update -qq >/dev/null && apt-get install -y -qq libmpv2 libgl1 libfontconfig1 libx11-6 libxrender1 libxi6 libxtst6 fonts-dejavu-core >/dev/null 2>&1 || exit 1
    ./gradlew --no-daemon "$@"; rc=$?
    chown -R "$OWNER" "$PWD" /gradle-home; exit $rc' _ "$@"
