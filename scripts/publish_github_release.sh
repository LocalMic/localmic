#!/usr/bin/env bash
set -euo pipefail

# One-command GitHub Repository + v0.1.0 FOSS Release Publisher for LocalMic
# Usage:
#   ./scripts/publish_github_release.sh <owner/repo> [--private]
# Example (once you create your GitHub org, e.g. `localmic`):
#   ./scripts/publish_github_release.sh localmic/localmic

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <owner/repo> [--private]"
  echo "Example: $0 localmic/localmic"
  exit 1
fi

TARGET_REPO="$1"
VISIBILITY="--public"
if [[ "${2:-}" == "--private" ]]; then
  VISIBILITY="--private"
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

TAG="v0.1.0"
APK_SRC="app/build/outputs/apk/oss/release/app-oss-release.apk"
RELEASE_DIR="build/release-dist"
APK_OUT="${RELEASE_DIR}/localmic-${TAG}-oss.apk"

if [[ ! -f "$APK_SRC" ]]; then
  echo "Building signed OSS release APK..."
  export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
  export PATH="$JAVA_HOME/bin:$PATH"
  ./gradlew assembleOssRelease
fi

echo "Verifying zero proprietary billing classes in $APK_SRC..."
if unzip -l "$APK_SRC" | grep -qi "billingclient"; then
  echo "ABORT: billingclient symbols detected in OSS APK!"
  exit 1
fi

mkdir -p "$RELEASE_DIR"
cp "$APK_SRC" "$APK_OUT"
shasum -a 256 "$APK_OUT" > "${APK_OUT}.sha256"

# Update F-Droid metadata URLs to match chosen GitHub org/repo if different
sed -i.bak "s|https://github.com/localmic/localmic|https://github.com/${TARGET_REPO}|g" fastlane/fdroid/org.localmic.app.oss.yml
rm -f fastlane/fdroid/org.localmic.app.oss.yml.bak
if ! git diff --quiet fastlane/fdroid/org.localmic.app.oss.yml; then
  git add fastlane/fdroid/org.localmic.app.oss.yml
  git commit -m "chore(fdroid): point metadata URLs to ${TARGET_REPO}"
fi

if ! gh repo view "$TARGET_REPO" >/dev/null 2>&1; then
  echo "Creating GitHub repository $TARGET_REPO ($VISIBILITY)..."
  gh repo create "$TARGET_REPO" "$VISIBILITY" \
    --description "All-day local Android voice capture, offline speech-to-text (sherpa-onnx), and durable workflow routing. Zero cloud fees." \
    --homepage "https://localmic.org"
fi

REMOTE_URL="https://github.com/${TARGET_REPO}.git"
if git remote get-url origin >/dev/null 2>&1; then
  git remote set-url origin "$REMOTE_URL"
else
  git remote add origin "$REMOTE_URL"
fi

echo "Pushing main branch and ${TAG} tag to ${TARGET_REPO}..."
git push -u origin main
if ! git rev-parse "$TAG" >/dev/null 2>&1; then
  git tag -a "$TAG" -m "LocalMic ${TAG}"
fi
git push origin "$TAG"

echo "Creating GitHub Release ${TAG} with signed FOSS APK + SHA-256..."
gh release create "$TAG" "$APK_OUT" "${APK_OUT}.sha256" \
  --repo "$TARGET_REPO" \
  --title "LocalMic ${TAG} (FOSS)" \
  --notes-file fastlane/metadata/android/en-US/changelogs/1.txt

echo "Done! Release live at: https://github.com/${TARGET_REPO}/releases/tag/${TAG}"
