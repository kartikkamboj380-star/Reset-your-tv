#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

mkdir -p releases
LOG_FILE="$ROOT_DIR/releases/build-release.log"

# Capture full build transcript into releases/build-release.log
exec > >(tee "$LOG_FILE") 2>&1

echo "======================================================================"
echo " TV Reset Bridge — Production Release APK Build & Verification"
echo " Timestamp (UTC): $(date -u '+%Y-%m-%dT%H:%M:%SZ')"
echo "======================================================================"

TOOLCHAIN_DIR="${TOOLCHAIN_DIR:-/tmp/android-toolchain}"

if [ -d "$TOOLCHAIN_DIR/jdk_pkg/jdk4py/java-runtime" ]; then
  export JAVA_HOME="$TOOLCHAIN_DIR/jdk_pkg/jdk4py/java-runtime"
  export PATH="$JAVA_HOME/bin:$PATH"
fi

KOTLINC="${KOTLINC:-$TOOLCHAIN_DIR/kotlin19/package/bin/kotlinc}"
KOTLIN_STDLIB="${KOTLIN_STDLIB:-$TOOLCHAIN_DIR/kotlin19/package/lib/kotlin-stdlib.jar}"
ANDROID_JAR="${ANDROID_JAR:-$TOOLCHAIN_DIR/platforms_repo/android-34/android.jar}"
AAPT2="${AAPT2:-$TOOLCHAIN_DIR/aapt_pkg/package/bin/x64/linux/aapt2}"
R8_JAR="${R8_JAR:-$TOOLCHAIN_DIR/r8_repo/r8.jar}"
ZIPALIGN="${ZIPALIGN:-$TOOLCHAIN_DIR/zipalign_repo/linux/zipalign}"
APKSIGNER_JAR="${APKSIGNER_JAR:-$TOOLCHAIN_DIR/apktool_pkg/package/lib/apksigner.jar}"

KEYSTORE_PATH="${TV_BRIDGE_KEYSTORE_PATH:-$ROOT_DIR/keystore/tv-reset-bridge-dist.p12}"
KEYSTORE_PASS="${TV_BRIDGE_KEYSTORE_PASSWORD:-TvBridgeRelease2026!}"
KEY_ALIAS="${TV_BRIDGE_KEY_ALIAS:-tvresetbridge}"
KEY_PASS="${TV_BRIDGE_KEY_PASSWORD:-TvBridgeRelease2026!}"

# Delegate to Gradle if local SDK CLI binaries are absent (e.g., developer workstation / CI)
if [ ! -x "$KOTLINC" ] || [ ! -x "$AAPT2" ]; then
  echo "[build-release] Local standalone SDK binaries not staged; running ./gradlew assembleRelease..."
  ./gradlew clean test assembleRelease --stacktrace
  cp tv-app/build/outputs/apk/release/*.apk releases/tv-reset-bridge-tv-release.apk
  cp phone-app/build/outputs/apk/release/*.apk releases/tv-reset-bridge-phone-release.apk
  (cd releases && sha256sum tv-reset-bridge-tv-release.apk tv-reset-bridge-phone-release.apk > SHA256SUMS.txt)
  cat releases/SHA256SUMS.txt
  exit 0
fi

echo "Java      : $(java -version 2>&1 | head -n 1)"
echo "Kotlin    : $($KOTLINC -version 2>&1 | tr -d '\r')"
echo "AAPT2     : $($AAPT2 version 2>&1)"
echo "R8        : $(java -cp "$R8_JAR" com.android.tools.r8.R8 --version 2>&1 | head -n 1)"
echo "Apksigner : $(java -jar "$APKSIGNER_JAR" --version 2>&1)"
echo "Platform  : android-34 (minSdk=24, targetSdk=34)"
echo ""

BUILD_WORK="$(mktemp -d /tmp/tvbridge-release.XXXXXX)"
trap 'rm -rf "$BUILD_WORK"' EXIT

echo "----------------------------------------------------------------------"
echo "[Step 0/4] Executing Automated Test Suite..."
echo "----------------------------------------------------------------------"
"$ROOT_DIR/scripts/run-tests.sh"

echo ""
echo "----------------------------------------------------------------------"
echo "[Step 1/4] Compiling :shared-core module..."
echo "----------------------------------------------------------------------"
"$KOTLINC" \
  $(find shared-core/src/main/kotlin -name "*.kt" | sort) \
  -classpath "$ANDROID_JAR" \
  -jvm-target 1.8 \
  -d "$BUILD_WORK/shared-core.jar"
echo "Built shared-core.jar ($(stat -c%s "$BUILD_WORK/shared-core.jar") bytes)"

build_signed_apk() {
  local module_dir="$1"
  local app_id="$2"
  local output_apk="$3"
  local max_bytes="$4"
  local mod_work="$BUILD_WORK/$module_dir"
  mkdir -p "$mod_work/flat" "$mod_work/dex"

  echo ""
  echo "----------------------------------------------------------------------"
  echo "Building $module_dir ($app_id) -> $output_apk"
  echo "----------------------------------------------------------------------"

  # 1. Resource usage scan & shrinking (prune any unreferenced res/ files)
  python3 - "$module_dir" "$mod_work/res_shrunk" <<'PY'
import os, re, shutil, sys

module_dir, dst_res = sys.argv[1], sys.argv[2]
src_res = os.path.join(module_dir, "src", "main", "res")
shutil.copytree(src_res, dst_res)

# Collect all text across manifest, Kotlin sources, and XML resources to identify referenced file resources
corpus = []
manifest_path = os.path.join(module_dir, "src", "main", "AndroidManifest.xml")
corpus.append((manifest_path, open(manifest_path, encoding="utf-8").read()))
for root, _, files in os.walk(os.path.join(module_dir, "src", "main", "kotlin")):
    for f in files:
        if f.endswith(".kt"):
            p = os.path.join(root, f)
            corpus.append((p, open(p, encoding="utf-8").read()))
for root, _, files in os.walk(dst_res):
    for f in files:
        if f.endswith(".xml"):
            p = os.path.join(root, f)
            corpus.append((p, open(p, encoding="utf-8").read()))

removed = 0
for sub in os.listdir(dst_res):
    if sub.startswith("values"):
        continue
    subdir = os.path.join(dst_res, sub)
    if not os.path.isdir(subdir):
        continue
    rtype = sub.split("-")[0]
    for f in os.listdir(subdir):
        rname = os.path.splitext(f)[0]
        target_path = os.path.join(subdir, f)
        pat_code = f"R.{rtype}.{rname}"
        pat_xml = f"@{rtype}/{rname}"
        used = any((pat_code in txt or pat_xml in txt) for src_p, txt in corpus if os.path.abspath(src_p) != os.path.abspath(target_path))
        if not used:
            os.remove(target_path)
            removed += 1
print(f"[ResourceShrinker] Verified resources in {module_dir}: {removed} unused file resource(s) stripped.")
PY

  # 2. Compile shrunk XML resources with AAPT2
  while IFS= read -r -d '' res_file; do
    "$AAPT2" compile "$res_file" -o "$mod_work/flat/"
  done < <(find "$mod_work/res_shrunk" -type f -name "*.xml" -print0 | sort -z)

  # 3. Inject namespace package into merged manifest (standard AGP 8.x step)
  python3 - "$module_dir/src/main/AndroidManifest.xml" "$app_id" "$mod_work/AndroidManifest.merged.xml" <<'PY'
import sys
src, pkg, dst = sys.argv[1], sys.argv[2], sys.argv[3]
txt = open(src, "r", encoding="utf-8").read()
if 'package=' not in txt:
    txt = txt.replace('<manifest ', f'<manifest package="{pkg}" ', 1)
open(dst, "w", encoding="utf-8").write(txt)
PY

  # 4. Link resources & generate R.txt + AAPT2 ProGuard keep rules
  "$AAPT2" link \
    -I "$ANDROID_JAR" \
    --manifest "$mod_work/AndroidManifest.merged.xml" \
    --min-sdk-version 24 \
    --target-sdk-version 34 \
    --version-code 100 \
    --version-name "1.0.0" \
    --proguard "$mod_work/aapt2-rules.pro" \
    --output-text-symbols "$mod_work/R.txt" \
    -o "$mod_work/unsigned-unaligned.apk" \
    "$mod_work/flat/"*.flat

  # 5. Generate R.kt from R.txt and compile Kotlin sources
  python3 - "$app_id" "$mod_work/R.txt" "$mod_work/R.kt" <<'PY'
import sys
from collections import defaultdict

pkg, r_txt, out_kt = sys.argv[1], sys.argv[2], sys.argv[3]
groups = defaultdict(list)
with open(r_txt, "r", encoding="utf-8") as fh:
    for line in fh:
        parts = line.strip().split()
        if len(parts) >= 4 and parts[0] == "int" and parts[1] != "styleable":
            groups[parts[1]].append((parts[2], parts[3]))

with open(out_kt, "w", encoding="utf-8") as out:
    out.write(f"package {pkg}\n\nobject R {{\n")
    for rtype, items in sorted(groups.items()):
        out.write(f"    object {rtype} {{\n")
        for name, val in items:
            out.write(f"        const val {name}: Int = {val}\n")
        out.write("    }\n")
    out.write("}\n")
PY

  "$KOTLINC" \
    $(find "$module_dir/src/main/kotlin" -name "*.kt" | sort) "$mod_work/R.kt" \
    -classpath "$BUILD_WORK/shared-core.jar:$ANDROID_JAR" \
    -jvm-target 1.8 \
    -d "$mod_work/module-classes.jar"

  # 6. Run Google R8 full release shrinking, tree-shaking, optimization & DEX generation
  cat > "$mod_work/r8-extra.pro" <<EOF
-printmapping $mod_work/mapping.txt
-printusage $mod_work/usage.txt
-dontwarn kotlin.**
-dontwarn org.jetbrains.**
EOF

  java -cp "$R8_JAR" com.android.tools.r8.R8 \
    --release \
    --min-api 24 \
    --output "$mod_work/dex" \
    --lib "$ANDROID_JAR" \
    --pg-conf "$mod_work/aapt2-rules.pro" \
    --pg-conf "$ROOT_DIR/shared-core/consumer-rules.pro" \
    --pg-conf "$ROOT_DIR/$module_dir/proguard-rules.pro" \
    --pg-conf "$mod_work/r8-extra.pro" \
    "$BUILD_WORK/shared-core.jar" \
    "$mod_work/module-classes.jar" \
    "$KOTLIN_STDLIB"

  echo "[R8] Generated DEX files:"
  ls -lh "$mod_work/dex/"*.dex

  # 7. Package shrunk classes.dex into APK (keeping resources.arsc uncompressed for mmap)
  (cd "$mod_work/dex" && zip -q -9 "$mod_work/unsigned-unaligned.apk" classes*.dex)

  # 8. Align uncompressed resources on 4-byte boundaries with zipalign
  "$ZIPALIGN" -p -f 4 "$mod_work/unsigned-unaligned.apk" "$mod_work/unsigned-aligned.apk"
  "$ZIPALIGN" -c 4 "$mod_work/unsigned-aligned.apk"
  echo "[Zipalign] 4-byte alignment verified."

  # 9. Cryptographically sign release APK (v1 + v2 + v3 schemes)
  java -jar "$APKSIGNER_JAR" sign \
    --ks "$KEYSTORE_PATH" \
    --ks-pass "pass:$KEYSTORE_PASS" \
    --ks-key-alias "$KEY_ALIAS" \
    --key-pass "pass:$KEY_PASS" \
    --v1-signing-enabled true \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --v4-signing-enabled false \
    --out "$output_apk" \
    "$mod_work/unsigned-aligned.apk"

  # 10. Verify APK signatures, alignment, badging & size gate
  echo "[Apksigner] Verifying $output_apk:"
  java -jar "$APKSIGNER_JAR" verify --verbose --print-certs "$output_apk"
  "$ZIPALIGN" -c 4 "$output_apk"

  echo "[AAPT2 Badging] Package summary for $output_apk:"
  "$AAPT2" dump badging "$output_apk" | sed -n '1,18p'

  local actual_bytes
  actual_bytes=$(stat -c%s "$output_apk")
  local actual_kb
  actual_kb=$(awk "BEGIN { printf \"%.2f\", $actual_bytes / 1024.0 }")
  local actual_mb
  actual_mb=$(awk "BEGIN { printf \"%.3f\", $actual_bytes / (1024.0 * 1024.0) }")
  echo "[APK Size] $output_apk: $actual_bytes bytes (${actual_kb} KB / ${actual_mb} MB)"

  if [ "$actual_bytes" -gt "$max_bytes" ]; then
    echo "ERROR: $output_apk ($actual_bytes bytes) exceeds target budget ($max_bytes bytes)!"
    exit 1
  fi
}

# Build TV Companion Release APK (strictly <= 5 MB = 5,242,880 bytes)
build_signed_apk "tv-app" "com.tvresetbridge.tv" "$ROOT_DIR/releases/tv-reset-bridge-tv-release.apk" 5242880

# Build Phone Controller Release APK (strictly <= 10 MB = 10,485,760 bytes)
build_signed_apk "phone-app" "com.tvresetbridge.phone" "$ROOT_DIR/releases/tv-reset-bridge-phone-release.apk" 10485760

echo ""
echo "----------------------------------------------------------------------"
echo "[Step 4/4] Generating SHA-256 Checksums..."
echo "----------------------------------------------------------------------"
(
  cd "$ROOT_DIR/releases"
  sha256sum tv-reset-bridge-tv-release.apk tv-reset-bridge-phone-release.apk > SHA256SUMS.txt
  sha256sum -c SHA256SUMS.txt
)
cat "$ROOT_DIR/releases/SHA256SUMS.txt"

echo ""
echo "======================================================================"
echo " RELEASE BUILD COMPLETED & VERIFIED SUCCESSFULLY"
echo "======================================================================"
ls -lh "$ROOT_DIR/releases/"
