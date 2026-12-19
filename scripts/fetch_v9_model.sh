#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
ASSET_DIR="${REPO_ROOT}/app/src/main/assets/novel-guard-v9-onnx"
MANIFEST="${ASSET_DIR}/model_manifest.json"

if [[ ! -f "${MANIFEST}" ]]; then
  echo "ERROR: Manifest not found: ${MANIFEST}" >&2
  exit 1
fi

read_field() {
  python3 -c "import json,sys; print(json.load(open(sys.argv[1]))[sys.argv[2]])" "${MANIFEST}" "$1"
}

sha256_of() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  elif command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    python3 -c "import hashlib,sys
h=hashlib.sha256()
with open(sys.argv[1],'rb') as f:
    for chunk in iter(lambda: f.read(1048576), b''):
        h.update(chunk)
print(h.hexdigest())" "$1"
  fi
}

FILE_NAME="$(read_field fileName)"
EXPECTED_SIZE="$(read_field sizeBytes)"
EXPECTED_SHA256="$(read_field sha256)"
REPO="$(read_field repo)"
RELEASE_TAG="$(read_field releaseTag)"
DOWNLOAD_URL="$(read_field downloadUrl)"
TARGET="${ASSET_DIR}/${FILE_NAME}"

mkdir -p "${ASSET_DIR}"

if [[ -f "${TARGET}" ]]; then
  ACTUAL_SHA256="$(sha256_of "${TARGET}")"
  if [[ "${ACTUAL_SHA256}" == "${EXPECTED_SHA256}" ]]; then
    echo "OK: ${FILE_NAME} already present with matching SHA256 (${ACTUAL_SHA256})"
    exit 0
  fi
  echo "WARN: Existing ${FILE_NAME} SHA256 mismatch (${ACTUAL_SHA256} != ${EXPECTED_SHA256}); re-downloading..." >&2
fi

TMP_FILE="${TARGET}.tmp.$$"
trap 'rm -f "${TMP_FILE}"' EXIT

echo "Downloading ${FILE_NAME} (${EXPECTED_SIZE} bytes) from ${DOWNLOAD_URL}..."
if command -v curl >/dev/null 2>&1 && curl -fL --retry 3 --retry-delay 2 -o "${TMP_FILE}" "${DOWNLOAD_URL}"; then
  :
elif command -v gh >/dev/null 2>&1; then
  echo "curl failed; falling back to gh release download (${REPO} ${RELEASE_TAG})..." >&2
  gh release download "${RELEASE_TAG}" --repo "${REPO}" --pattern "${FILE_NAME}" --output "${TMP_FILE}" --clobber
else
  echo "ERROR: Failed to download ${FILE_NAME} via curl and gh is unavailable." >&2
  exit 1
fi

ACTUAL_SHA256="$(sha256_of "${TMP_FILE}")"
if [[ "${ACTUAL_SHA256}" != "${EXPECTED_SHA256}" ]]; then
  echo "ERROR: SHA256 mismatch for downloaded ${FILE_NAME}: got ${ACTUAL_SHA256}, expected ${EXPECTED_SHA256}" >&2
  exit 1
fi

mv -f "${TMP_FILE}" "${TARGET}"
echo "OK: Downloaded and verified ${TARGET} (SHA256 ${ACTUAL_SHA256})"
