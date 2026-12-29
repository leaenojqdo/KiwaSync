#!/usr/bin/env bash
set -euo pipefail

# Compilación reproducible del motor oficial rclone (librclone.aar) para KiwaSync.
# Requisitos: Go compatible con go.mod de rclone, Android SDK + NDK r28+, JDK, git, unzip, readelf, javap.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
VERSION_FILE="${SCRIPT_DIR}/rclone-version.properties"

if [[ ! -f "${VERSION_FILE}" ]]; then
  echo "ERROR: Archivo de versión no encontrado: ${VERSION_FILE}" >&2
  exit 1
fi
# shellcheck disable=SC1090
source <(tr -d '\r' < "${VERSION_FILE}")

RCLONE_VERSION="${RCLONE_VERSION_OVERRIDE:-${RCLONE_VERSION:?RCLONE_VERSION no definida}}"
ANDROID_API="${ANDROID_API_OVERRIDE:-${ANDROID_API:-30}}"
GOMOBILE_TARGETS="${GOMOBILE_TARGETS_OVERRIDE:-${GOMOBILE_TARGETS:-android/arm64}}"
ANDROID_NDK_VERSION="${ANDROID_NDK_VERSION:-28.0.13004108}"
OUT_DIR="${REPO_ROOT}/app/libs"
OUT_AAR="${OUT_DIR}/librclone.aar"
PATCH_FILE="${SCRIPT_DIR}/patches/kiwasync_env.go"
WORK_DIR="${WORK_DIR:-/tmp/kiwasync-rclone-build}"

# Validación de tag estable oficial (vX.Y.Z)
if [[ ! "${RCLONE_VERSION}" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "ERROR: RCLONE_VERSION debe ser una release estable etiquetada (vX.Y.Z), recibido: ${RCLONE_VERSION}" >&2
  exit 1
fi

for tool in git go unzip readelf javap sha256sum; do
  if ! command -v "${tool}" >/dev/null 2>&1; then
    echo "ERROR: Herramienta requerida no encontrada: ${tool}" >&2
    exit 1
  fi
done

if [[ ! -f "${PATCH_FILE}" ]]; then
  echo "ERROR: Parche de entorno no encontrado: ${PATCH_FILE}" >&2
  exit 1
fi

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  if [[ -n "${ANDROID_SDK_ROOT:-}" && -d "${ANDROID_SDK_ROOT}/ndk/${ANDROID_NDK_VERSION}" ]]; then
    export ANDROID_NDK_HOME="${ANDROID_SDK_ROOT}/ndk/${ANDROID_NDK_VERSION}"
  elif [[ -n "${ANDROID_SDK_ROOT:-}" && -d "${ANDROID_SDK_ROOT}/ndk" ]]; then
    LATEST_NDK="$(ls -1 "${ANDROID_SDK_ROOT}/ndk" | sort -V | tail -n 1 || true)"
    if [[ -n "${LATEST_NDK}" ]]; then
      export ANDROID_NDK_HOME="${ANDROID_SDK_ROOT}/ndk/${LATEST_NDK}"
    fi
  fi
fi

if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "${ANDROID_NDK_HOME}" ]]; then
  echo "ERROR: ANDROID_NDK_HOME no encontrado. Se requiere Android NDK 28+ para alineación ELF de 16 KB." >&2
  exit 1
fi

# Verificar versión mayor de NDK >= 28
NDK_MAJOR="$(basename "${ANDROID_NDK_HOME}" | cut -d'.' -f1)"
if [[ "${NDK_MAJOR}" =~ ^[0-9]+$ ]] && (( NDK_MAJOR < 28 )); then
  echo "ERROR: NDK ${NDK_MAJOR} detectado; KiwaSync exige Android NDK 28 o superior." >&2
  exit 1
fi

mkdir -p "${OUT_DIR}" "${WORK_DIR}"
rm -rf "${WORK_DIR}/rclone" "${WORK_DIR}/verify"

echo "==> KiwaSync Native Build"
echo "    rclone tag : ${RCLONE_VERSION}"
echo "    targets    : ${GOMOBILE_TARGETS}"
echo "    androidapi : ${ANDROID_API}"
echo "    NDK        : ${ANDROID_NDK_HOME}"
echo "    Go actual  : $(go version)"

echo "==> Clonando release estable oficial de rclone (${RCLONE_VERSION})..."
git clone --depth 1 --branch "${RCLONE_VERSION}" https://github.com/rclone/rclone.git "${WORK_DIR}/rclone"

# Validar versión de Go contra go.mod de rclone
REQUIRED_GO="$(grep -E '^go [0-9]+\.[0-9]+' "${WORK_DIR}/rclone/go.mod" | head -n1 | awk '{print $2}')"
CURRENT_GO="$(go env GOVERSION | sed -E 's/^go([0-9]+\.[0-9]+(\.[0-9]+)?).*/\1/')"
echo "    go.mod req : ${REQUIRED_GO}"
echo "    Go GOVERSION: ${CURRENT_GO}"

ver_gte() {
  # devuelve 0 si $1 >= $2
  printf '%s\n%s\n' "$2" "$1" | sort -V -C
}

if ! ver_gte "${CURRENT_GO}" "${REQUIRED_GO}"; then
  echo "ERROR: Go ${CURRENT_GO} es inferior a lo exigido por rclone ${RCLONE_VERSION} (go ${REQUIRED_GO})." >&2
  exit 1
fi

echo "==> Aplicando shim mínimo documentado (kiwasync_env.go) en librclone/gomobile..."
cp "${PATCH_FILE}" "${WORK_DIR}/rclone/librclone/gomobile/kiwasync_env.go"

echo "==> Aplicando compatibilidad DLNA/SSDP Android 11+ sin Netlink..."
DMS_ANDROID_COMMIT="ed8d06b42166c34d490d1171cead1989db2abc2e"
DLNA_PATCH="${SCRIPT_DIR}/patches/kiwasync_dlna_android.patch"
if [[ ! -s "${DLNA_PATCH}" ]]; then echo "ERROR: Falta ${DLNA_PATCH}" >&2; exit 1; fi
(
  cd "${WORK_DIR}/rclone"
  # Resolve the upstream commit to its immutable Go pseudo-version in go.mod/go.sum.
  go get "github.com/anacrolix/dms@${DMS_ANDROID_COMMIT}"
  go mod download github.com/anacrolix/dms
  git apply --check "${DLNA_PATCH}"
  git apply "${DLNA_PATCH}"
  gofmt -w cmd/serve/dlna/dlna.go cmd/serve/dlna/kiwasync_android_test.go
  go test ./cmd/serve/dlna
)

echo "==> Instalando herramientas gomobile / gobind..."
MOBILE_VER="$(grep -E 'golang\.org/x/mobile[[:space:]]+v' "${WORK_DIR}/rclone/go.mod" | head -n1 | awk '{print $2}' || true)"
if [[ -n "${MOBILE_VER}" ]]; then
  echo "    Alineando gomobile/gobind con go.mod de rclone: ${MOBILE_VER}"
  go install "golang.org/x/mobile/cmd/gobind@${MOBILE_VER}"
  go install "golang.org/x/mobile/cmd/gomobile@${MOBILE_VER}"
else
  go install golang.org/x/mobile/cmd/gobind@latest
  go install golang.org/x/mobile/cmd/gomobile@latest
fi
export PATH="$(go env GOPATH)/bin:${PATH}"

gomobile init

pushd "${WORK_DIR}/rclone" >/dev/null

# CGO_ENABLED=1 es obligatorio en Android para usar el resolver DNS de Bionic (sin /etc/resolv.conf).
# -Wl,-z,max-page-size=16384 garantiza alineación ELF de 16 KB (Android 15+ / Google Play).
export CGO_ENABLED=1
export CGO_LDFLAGS="-O2 -Wl,-z,max-page-size=16384"

echo "==> Compilando librclone.aar con gomobile bind..."
gomobile bind -v \
  -target="${GOMOBILE_TARGETS}" \
  -androidapi="${ANDROID_API}" \
  -javapkg=org.rclone \
  -ldflags="-s -w" \
  -o "${OUT_AAR}" \
  ./librclone/gomobile

popd >/dev/null

if [[ ! -s "${OUT_AAR}" ]]; then
  echo "ERROR: No se generó ${OUT_AAR} o está vacío." >&2
  exit 1
fi

echo "==> Desempaquetando y verificando AAR..."
mkdir -p "${WORK_DIR}/verify"
unzip -q "${OUT_AAR}" -d "${WORK_DIR}/verify"

# 1. Verificar ABI requerida (arm64-v8a)
if [[ "${GOMOBILE_TARGETS}" == *"android/arm64"* ]]; then
  if [[ ! -f "${WORK_DIR}/verify/jni/arm64-v8a/libgojni.so" ]]; then
    echo "ERROR: Falta jni/arm64-v8a/libgojni.so en librclone.aar" >&2
    exit 1
  fi
fi

# 2. Verificar alineación ELF de 16 KB (0x4000) en cada .so
for so_file in "${WORK_DIR}"/verify/jni/*/libgojni.so; do
  echo "    Verificando alineación ELF de ${so_file}..."
  LOAD_LINES="$(readelf -lW "${so_file}" | awk '$1 == "LOAD"')"
  echo "${LOAD_LINES}"
  while IFS= read -r line; do
    [[ -z "${line}" ]] && continue
    ALIGN_HEX="$(echo "${line}" | awk '{print $NF}')"
    if [[ ! "${ALIGN_HEX}" =~ ^0x[0-9a-fA-F]+$ ]]; then
      echo "ERROR: No se pudo parsear Align ELF en ${so_file}: ${line}" >&2
      exit 1
    fi
    if (( 16#${ALIGN_HEX#0x} < 0x4000 )); then
      echo "ERROR: Segmento LOAD en ${so_file} no alineado a >=16 KB (Align=${ALIGN_HEX})" >&2
      exit 1
    fi
  done <<< "${LOAD_LINES}"
done

# 3. Verificar firmas Java generadas vs contrato Kotlin (LibrcloneEngine.kt)
CLASSES_JAR="${WORK_DIR}/verify/classes.jar"
if [[ ! -f "${CLASSES_JAR}" ]]; then
  echo "ERROR: classes.jar no encontrado dentro de librclone.aar" >&2
  exit 1
fi

echo "    Verificando métodos Java en org.rclone.gomobile.Gomobile..."
GOMOBILE_SIGS="$(javap -cp "${CLASSES_JAR}" org.rclone.gomobile.Gomobile)"
echo "${GOMOBILE_SIGS}"
for required in \
  "rcloneInitialize()" \
  "rcloneRPC(java.lang.String, java.lang.String)" \
  "rcloneFinalize()" \
  "rcloneSetConfigPath(java.lang.String)" \
  "rcloneSetConfigPassword(java.lang.String)" \
  "rcloneClearConfigPassword()" \
  "rcloneSetEnv(java.lang.String, java.lang.String)" \
  "rcloneUnsetEnv(java.lang.String)" \
  "rcloneDecryptConfigBytes(byte[], java.lang.String)" \
  "rcloneEncryptConfigBytes(byte[], java.lang.String)" \
  "rcloneValidateConfigBytes(byte[])"; do
  if ! echo "${GOMOBILE_SIGS}" | grep -Fq "${required}"; then
    echo "ERROR: Falta método requerido en org.rclone.gomobile.Gomobile: ${required}" >&2
    exit 1
  fi
done

RESULT_SIGS="$(javap -cp "${CLASSES_JAR}" org.rclone.gomobile.RcloneRPCResult)"
for required in "getStatus()" "getOutput()"; do
  if ! echo "${RESULT_SIGS}" | grep -Fq "${required}"; then
    echo "ERROR: Falta método requerido en org.rclone.gomobile.RcloneRPCResult: ${required}" >&2
    exit 1
  fi
done

SHA256="$(sha256sum "${OUT_AAR}" | awk '{print $1}')"
echo "${SHA256}  librclone.aar" > "${OUT_AAR}.sha256"

cat > "${OUT_DIR}/librclone-meta.json" <<EOF
{
  "rcloneVersion": "${RCLONE_VERSION}",
  "goVersion": "${CURRENT_GO}",
  "requiredGoVersion": "${REQUIRED_GO}",
  "ndkVersion": "$(basename "${ANDROID_NDK_HOME}")",
  "androidApi": ${ANDROID_API},
  "targets": "${GOMOBILE_TARGETS}",
  "sha256": "${SHA256}"
}
EOF

echo "==> Verificación completa. Artefactos generados:"
ls -lh "${OUT_AAR}" "${OUT_AAR}.sha256" "${OUT_DIR}/librclone-meta.json"
cat "${OUT_DIR}/librclone-meta.json"
