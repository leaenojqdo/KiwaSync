#!/usr/bin/env bash
set -euo pipefail

# Reproducible build script for KiwaSync's official rclone native engine (librclone.aar).
# Requirements: Go (matching rclone go.mod), Android SDK + NDK r28+, Java JDK, unzip, readelf.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"

RCLONE_VERSION="${RCLONE_VERSION:-v1.69.1}"
ANDROID_API="${ANDROID_API:-30}"
GOMOBILE_TARGETS="${GOMOBILE_TARGETS:-android/arm64}"
OUT_DIR="${REPO_ROOT}/app/libs"
OUT_AAR="${OUT_DIR}/librclone.aar"
WORK_DIR="${WORK_DIR:-/tmp/kiwasync-rclone-build}"

if ! command -v go >/dev/null 2>&1; then
  echo "ERROR: 'go' no está instalado en este entorno." >&2
  exit 1
fi

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  if [[ -n "${ANDROID_SDK_ROOT:-}" && -d "${ANDROID_SDK_ROOT}/ndk" ]]; then
    LATEST_NDK="$(ls -1 "${ANDROID_SDK_ROOT}/ndk" | sort -V | tail -n 1 || true)"
    if [[ -n "${LATEST_NDK}" ]]; then
      export ANDROID_NDK_HOME="${ANDROID_SDK_ROOT}/ndk/${LATEST_NDK}"
    fi
  fi
fi

if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "${ANDROID_NDK_HOME}" ]]; then
  echo "ERROR: ANDROID_NDK_HOME no configurado o no encontrado (se requiere NDK r28+ para alineación 16 KB)." >&2
  exit 1
fi

echo "==> KiwaSync Native Build"
echo "    rclone tag : ${RCLONE_VERSION}"
echo "    targets    : ${GOMOBILE_TARGETS}"
echo "    androidapi : ${ANDROID_API}"
echo "    NDK        : ${ANDROID_NDK_HOME}"

mkdir -p "${OUT_DIR}" "${WORK_DIR}"
rm -rf "${WORK_DIR}/rclone"

echo "==> Instalando herramientas gomobile / gobind..."
go install golang.org/x/mobile/cmd/gobind@latest
go install golang.org/x/mobile/cmd/gomobile@latest
export PATH="$(go env GOPATH)/bin:${PATH}"

gomobile init

echo "==> Clonando rclone oficial (${RCLONE_VERSION})..."
git clone --depth 1 --branch "${RCLONE_VERSION}" https://github.com/rclone/rclone.git "${WORK_DIR}/rclone"

pushd "${WORK_DIR}/rclone" >/dev/null

# CGO_ENABLED=1 es obligatorio en Android para delegar la resolución DNS a Bionic (sin /etc/resolv.conf).
# -Wl,-z,max-page-size=16384 asegura alineación de 16 KB exigida por Android 15+ / Google Play.
export CGO_ENABLED=1
export CGO_LDFLAGS="-O2 -s -w -Wl,-z,max-page-size=16384"

echo "==> Compilando librclone.aar vía gomobile bind..."
gomobile bind -v \
  -target="${GOMOBILE_TARGETS}" \
  -androidapi="${ANDROID_API}" \
  -javapkg=org.rclone \
  -ldflags="-s -w" \
  -o "${OUT_AAR}" \
  ./librclone/gomobile

popd >/dev/null

echo "==> Verificando alineación ELF de 16 KB (0x4000)..."
VERIFY_DIR="${WORK_DIR}/verify"
rm -rf "${VERIFY_DIR}"
mkdir -p "${VERIFY_DIR}"
unzip -q "${OUT_AAR}" -d "${VERIFY_DIR}"

if command -v readelf >/dev/null 2>&1; then
  for so_file in "${VERIFY_DIR}"/jni/*/libgojni.so; do
    echo "    Revisando ${so_file}:"
    readelf -l "${so_file}" | grep -E "LOAD|Align" || true
    if ! readelf -l "${so_file}" | grep -q "0x4000"; then
      echo "ERROR: ${so_file} no presenta alineación de 16 KB (0x4000)." >&2
      exit 1
    fi
  done
else
  echo "ADVERTENCIA: 'readelf' no encontrado; omitiendo comprobación automática de 16 KB."
fi

sha256sum "${OUT_AAR}" > "${OUT_AAR}.sha256"
echo "==> Artefacto generado correctamente:"
ls -lh "${OUT_AAR}"
cat "${OUT_AAR}.sha256"
