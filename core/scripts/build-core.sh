#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CORE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
REPO_DIR="$(cd "${CORE_DIR}/.." && pwd)"

MAIN_CLASSES="${CORE_DIR}/build/classes/java/main"
TEST_CLASSES="${CORE_DIR}/build/classes/java/test"
LIBS_DIR="${CORE_DIR}/build/libs"
CORE_JAR="${LIBS_DIR}/teleport-netopt-core-2.0.0-core-prototype-v2.2.5.jar"

echo "=== Teleport NetOpt Core Standalone Java 17 Build ==="
java -version

echo "[1/5] Checking zero forbidden dependencies in core/src/ ..."
if grep -rnE '(^|[^/*])(net\.minecraft|net\.minecraftforge|io\.netty|it\.unimi\.dsi\.fastutil|org\.spongepowered|java\.lang\.reflect)' "${CORE_DIR}/src" | grep -vE ':[0-9]+:\s*(//|\*|/\*)'; then
  echo "ERROR: Forbidden dependency detected in core/src/" >&2
  exit 1
fi
echo "[PASS] verifyZeroForbiddenDependencies: 0 violations."

echo "[2/5] Compiling core/src/main/java with --release 17 -Xlint:all -Werror ..."
rm -rf "${CORE_DIR}/build"
mkdir -p "${MAIN_CLASSES}" "${TEST_CLASSES}" "${LIBS_DIR}"
find "${CORE_DIR}/src/main/java" -name "*.java" -print0 | xargs -0 javac --release 17 -encoding UTF-8 -Xlint:all -Werror -d "${MAIN_CLASSES}"

echo "[3/5] Packaging ${CORE_JAR} ..."
jar --create --file "${CORE_JAR}" -C "${MAIN_CLASSES}" .

echo "[4/5] Compiling & running CoreSelfTest ..."
find "${CORE_DIR}/src/test/java" -name "*.java" -print0 | xargs -0 javac --release 17 -encoding UTF-8 -Xlint:all -Werror -cp "${CORE_JAR}" -d "${TEST_CLASSES}"
java -cp "${CORE_JAR}:${TEST_CLASSES}" com.teleportnetopt.core.CoreSelfTest

echo "[5/5] Compiling & running CoreReferenceDifferentialTest ..."
DRR_DIR="${REPO_DIR}/tnp-bench/drr-model"
mkdir -p "${DRR_DIR}/out"
javac --release 17 -encoding UTF-8 -Xlint:all -Werror -cp "${CORE_JAR}" -d "${DRR_DIR}/out" "${DRR_DIR}"/*.java
java -cp "${DRR_DIR}/out:${CORE_JAR}" drrmodel.CoreReferenceDifferentialTest

echo "=== CORE STANDALONE BUILD + DIFFERENTIAL VERIFICATION: SUCCESS ==="
