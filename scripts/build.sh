#!/usr/bin/env bash
# 零 Gradle Linux/CI 构建脚本：aapt2 -> javac --release 8 -> d8 -> zipalign -> apksigner
set -euo pipefail

PROJ_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CFG_FILE="${PROJ_DIR}/build.cfg"

read_cfg() {
    local key="$1"
    local def="$2"
    if [[ -f "${CFG_FILE}" ]]; then
        local val
        val="$(grep -E "^${key}=" "${CFG_FILE}" | tail -n 1 | cut -d'=' -f2- | tr -d '\r' | xargs || true)"
        if [[ -n "${val}" ]]; then
            echo "${val}"
            return
        fi
    fi
    echo "${def}"
}

PKG_NAME="$(read_cfg package_name com.blebulb.app)"
APP_LABEL="$(read_cfg app_label ble-bulb)"
VER_NAME="${VERSION_NAME:-$(read_cfg version_name 1.0.0)}"
VER_CODE="${VERSION_CODE:-$(read_cfg version_code 1)}"
MIN_SDK="$(read_cfg min_sdk 24)"
TARGET_SDK="$(read_cfg target_sdk 35)"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "${SDK}" || ! -d "${SDK}" ]]; then
    echo "ERROR: ANDROID_HOME / ANDROID_SDK_ROOT not set or missing" >&2
    exit 1
fi

BT_DIR="${SDK}/build-tools/35.0.0"
if [[ ! -d "${BT_DIR}" ]]; then
    BT_DIR="$(find "${SDK}/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
fi
PLAT_JAR="${SDK}/platforms/android-34/android.jar"
if [[ ! -f "${PLAT_JAR}" ]]; then
    PLAT_JAR="$(find "${SDK}/platforms" -maxdepth 2 -name android.jar | sort -V | tail -n 1)"
fi

OUT_DIR="${OUT_DIR:-${PROJ_DIR}/out}"
GEN_DIR="${PROJ_DIR}/build/gen"
CLS_DIR="${PROJ_DIR}/build/classes"
FLAT_DIR="${PROJ_DIR}/build/flat"

rm -rf "${GEN_DIR}" "${CLS_DIR}" "${FLAT_DIR}"
mkdir -p "${OUT_DIR}" "${GEN_DIR}" "${CLS_DIR}" "${FLAT_DIR}"

echo "== Building ${PKG_NAME} v${VER_NAME} (code=${VER_CODE}) =="
echo "SDK=${SDK} | build-tools=$(basename "${BT_DIR}") | platform=$(basename "$(dirname "${PLAT_JAR}")")"

echo "== aapt2 compile =="
RES_SOURCE="${PROJ_DIR}/build/res-source"
rm -rf "${RES_SOURCE}"
mkdir -p "${RES_SOURCE}"
while IFS= read -r -d '' file; do
    rel="${file#"${PROJ_DIR}/res/"}"
    target="${RES_SOURCE}/${rel}"
    mkdir -p "$(dirname "${target}")"
    cp "${file}" "${target}"
done < <(find "${PROJ_DIR}/res" -type f ! -name '*.md' -print0)
"${BT_DIR}/aapt2" compile --dir "${RES_SOURCE}" -o "${FLAT_DIR}/res.zip"

echo "== aapt2 link =="
UNSIGNED_APK="${OUT_DIR}/base_unsigned.apk"
rm -f "${UNSIGNED_APK}" "${OUT_DIR}/base_aligned.apk" "${OUT_DIR}/classes.dex"
"${BT_DIR}/aapt2" link -o "${UNSIGNED_APK}" \
    -I "${PLAT_JAR}" \
    --manifest "${PROJ_DIR}/AndroidManifest.xml" \
    --java "${GEN_DIR}" \
    --auto-add-overlay \
    --min-sdk-version "${MIN_SDK}" \
    --target-sdk-version "${TARGET_SDK}" \
    --version-code "${VER_CODE}" \
    --version-name "${VER_NAME}" \
    "${FLAT_DIR}/res.zip"

echo "== javac =="
JAVA_LIST="${PROJ_DIR}/build/java_sources.txt"
find "${PROJ_DIR}/src" -name '*.java' | sort > "${JAVA_LIST}"
echo "${GEN_DIR}/com/blebulb/app/R.java" >> "${JAVA_LIST}"
javac --release 8 -encoding UTF-8 -nowarn -classpath "${PLAT_JAR}" -d "${CLS_DIR}" @"${JAVA_LIST}"

echo "== d8 =="
D8_ARGS="${PROJ_DIR}/build/d8_args.txt"
{
    echo "--release"
    echo "--min-api"
    echo "${MIN_SDK}"
    echo "--lib"
    echo "${PLAT_JAR}"
    echo "--output"
    echo "${OUT_DIR}"
    find "${CLS_DIR}" -name '*.class' | sort
} > "${D8_ARGS}"
"${BT_DIR}/d8" @"${D8_ARGS}"

if [[ ! -f "${OUT_DIR}/classes.dex" ]]; then
    echo "ERROR: d8 did not produce classes.dex" >&2
    exit 1
fi

echo "== add classes.dex =="
python3 - "${UNSIGNED_APK}" "${OUT_DIR}/classes.dex" <<'PY'
import sys, zipfile
apk_path, dex_path = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk_path, 'a', compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write(dex_path, arcname='classes.dex')
PY

echo "== zipalign =="
ALIGNED_APK="${OUT_DIR}/base_aligned.apk"
"${BT_DIR}/zipalign" -p -f 4 "${UNSIGNED_APK}" "${ALIGNED_APK}"

echo "== apksigner =="
KS_PATH="${ANDROID_KEYSTORE_PATH:-${PROJ_DIR}/debug.keystore}"
KS_PASS="${ANDROID_KEYSTORE_PASS:-android}"
KS_ALIAS="${ANDROID_KEY_ALIAS:-blebulb}"

if [[ ! -f "${KS_PATH}" ]]; then
    keytool -genkeypair -v -keystore "${KS_PATH}" -alias "${KS_ALIAS}" \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass "${KS_PASS}" -keypass "${KS_PASS}" \
        -dname "CN=BLE Bulb, OU=Dev, O=BLE, L=Local, ST=Local, C=CN" >/dev/null 2>&1
fi

FINAL_APK="${OUT_DIR}/${APP_LABEL}-${VER_NAME}.apk"
"${BT_DIR}/apksigner" sign \
    --ks "${KS_PATH}" \
    --ks-pass "pass:${KS_PASS}" \
    --ks-key-alias "${KS_ALIAS}" \
    --key-pass "pass:${KS_PASS}" \
    --v1-signing-enabled true \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --out "${FINAL_APK}" \
    "${ALIGNED_APK}"

echo "== verify =="
"${BT_DIR}/apksigner" verify --print-certs "${FINAL_APK}" | head -n 6
SHA256="$(sha256sum "${FINAL_APK}" | awk '{print $1}')"
SIZE="$(stat -c%s "${FINAL_APK}")"
echo "${SHA256}  $(basename "${FINAL_APK}")" > "${OUT_DIR}/SHA256SUMS.txt"
echo "OK: ${FINAL_APK}"
echo "SIZE: ${SIZE}"
echo "SHA-256: ${SHA256}"
