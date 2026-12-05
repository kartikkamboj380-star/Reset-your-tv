#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

TOOLCHAIN_DIR="${TOOLCHAIN_DIR:-/tmp/android-toolchain}"

if [ -d "$TOOLCHAIN_DIR/jdk_pkg/jdk4py/java-runtime" ]; then
  export JAVA_HOME="$TOOLCHAIN_DIR/jdk_pkg/jdk4py/java-runtime"
  export PATH="$JAVA_HOME/bin:$PATH"
fi

KOTLINC="${KOTLINC:-$TOOLCHAIN_DIR/kotlin19/package/bin/kotlinc}"
KOTLIN_STDLIB="${KOTLIN_STDLIB:-$TOOLCHAIN_DIR/kotlin19/package/lib/kotlin-stdlib.jar}"
ANDROID_JAR="${ANDROID_JAR:-$TOOLCHAIN_DIR/platforms_repo/android-34/android.jar}"
JUNIT_JAR="${JUNIT_JAR:-$TOOLCHAIN_DIR/test-libs/junit-4.12.jar}"
HAMCREST_JAR="${HAMCREST_JAR:-$TOOLCHAIN_DIR/test-libs/hamcrest-core-1.3.jar}"
AAPT2="${AAPT2:-$TOOLCHAIN_DIR/aapt_pkg/package/bin/x64/linux/aapt2}"

# If standard Gradle + Maven internet access is available and local toolchain isn't staged, delegate to Gradle
if [ ! -x "$KOTLINC" ]; then
  echo "[run-tests] Using Gradle wrapper test runner..."
  exec ./gradlew test --stacktrace
fi

WORK_DIR="$(mktemp -d /tmp/tvbridge-tests.XXXXXX)"
trap 'rm -rf "$WORK_DIR"' EXIT

echo "============================================================"
echo " TV Reset Bridge — Automated JVM Unit & Integration Suite"
echo "============================================================"
echo "Java Runtime : $(java -version 2>&1 | head -n 1)"
echo "Kotlin       : $($KOTLINC -version 2>&1 | tr -d '\r')"

generate_r_kt() {
  local module_dir="$1"
  local pkg_name="$2"
  local out_kt="$3"
  local res_work="$WORK_DIR/res_${pkg_name}"
  mkdir -p "$res_work/flat"
  while IFS= read -r -d '' f; do
    "$AAPT2" compile "$f" -o "$res_work/flat/"
  done < <(find "$module_dir/src/main/res" -type f -name "*.xml" -print0)

  python3 - "$module_dir/src/main/AndroidManifest.xml" "$pkg_name" "$res_work/AndroidManifest.merged.xml" <<'PY'
import sys
src, pkg, dst = sys.argv[1], sys.argv[2], sys.argv[3]
txt = open(src, "r", encoding="utf-8").read()
if 'package=' not in txt:
    txt = txt.replace('<manifest ', f'<manifest package="{pkg}" ', 1)
open(dst, "w", encoding="utf-8").write(txt)
PY

  "$AAPT2" link \
    -I "$ANDROID_JAR" \
    --manifest "$res_work/AndroidManifest.merged.xml" \
    --output-text-symbols "$res_work/R.txt" \
    -o "$res_work/res.apk" \
    "$res_work/flat/"*.flat

  python3 - "$pkg_name" "$res_work/R.txt" "$out_kt" <<'PY'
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
}

echo "[1/4] Compiling :shared-core main & test sources..."
"$KOTLINC" \
  $(find shared-core/src/main/kotlin -name "*.kt") \
  -classpath "$ANDROID_JAR" \
  -jvm-target 1.8 \
  -d "$WORK_DIR/shared-core.jar"

"$KOTLINC" \
  $(find shared-core/src/test/kotlin -name "*.kt") \
  -Xfriend-paths="$WORK_DIR/shared-core.jar" \
  -classpath "$WORK_DIR/shared-core.jar:$ANDROID_JAR:$JUNIT_JAR:$HAMCREST_JAR" \
  -jvm-target 1.8 \
  -d "$WORK_DIR/shared-core-test.jar"

echo "[2/4] Compiling :tv-app main & test sources..."
generate_r_kt "tv-app" "com.tvresetbridge.tv" "$WORK_DIR/TvR.kt"
"$KOTLINC" \
  $(find tv-app/src/main/kotlin -name "*.kt") "$WORK_DIR/TvR.kt" \
  -classpath "$WORK_DIR/shared-core.jar:$ANDROID_JAR" \
  -jvm-target 1.8 \
  -d "$WORK_DIR/tv-app.jar"

"$KOTLINC" \
  $(find tv-app/src/test/kotlin -name "*.kt") \
  -Xfriend-paths="$WORK_DIR/tv-app.jar" \
  -classpath "$WORK_DIR/tv-app.jar:$WORK_DIR/shared-core.jar:$ANDROID_JAR:$JUNIT_JAR:$HAMCREST_JAR" \
  -jvm-target 1.8 \
  -d "$WORK_DIR/tv-app-test.jar"

echo "[3/4] Compiling :phone-app main & test sources..."
generate_r_kt "phone-app" "com.tvresetbridge.phone" "$WORK_DIR/PhoneR.kt"
"$KOTLINC" \
  $(find phone-app/src/main/kotlin -name "*.kt") "$WORK_DIR/PhoneR.kt" \
  -classpath "$WORK_DIR/shared-core.jar:$ANDROID_JAR" \
  -jvm-target 1.8 \
  -d "$WORK_DIR/phone-app.jar"

"$KOTLINC" \
  $(find phone-app/src/test/kotlin -name "*.kt") \
  -Xfriend-paths="$WORK_DIR/phone-app.jar" \
  -classpath "$WORK_DIR/phone-app.jar:$WORK_DIR/shared-core.jar:$ANDROID_JAR:$JUNIT_JAR:$HAMCREST_JAR" \
  -jvm-target 1.8 \
  -d "$WORK_DIR/phone-app-test.jar"

echo "[4/4] Running JUnit 4 test suites across all 3 modules..."
TEST_CP="$KOTLIN_STDLIB:$JUNIT_JAR:$HAMCREST_JAR:$WORK_DIR/shared-core.jar:$WORK_DIR/tv-app.jar:$WORK_DIR/phone-app.jar:$WORK_DIR/shared-core-test.jar:$WORK_DIR/tv-app-test.jar:$WORK_DIR/phone-app-test.jar:$ANDROID_JAR"

java -cp "$TEST_CP" org.junit.runner.JUnitCore \
  com.tvresetbridge.core.BridgeProtocolAndSecurityTest \
  com.tvresetbridge.tv.TvResetAndRemoteNavigationTest \
  com.tvresetbridge.phone.PhoneControllerIntegrationTest

echo "============================================================"
echo " ALL AUTOMATED TESTS PASSED SUCCESSFULLY"
echo "============================================================"
