#!/usr/bin/env bash
set -euo pipefail

root=$(cd -- "$(dirname -- "$0")/../.." && pwd)
work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/pretun-policy.XXXXXX")
trap 'rm -rf -- "$work"' EXIT
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Android SDK path is required}}
android_jar="$sdk/platforms/android-36/android.jar"
test -f "$android_jar"

compiler=$(command -v kotlinc || true)
if [[ -z $compiler ]]; then
  compiler="$root/hiddify-core/.kotlinc/kotlinc/bin/kotlinc"
fi

# Compile the actual policy and its JUnit test without resolving the Flutter debug engine.
maven=https://maven-central.storage-download.googleapis.com/maven2
curl -fLsS --retry 3 "$maven/junit/junit/4.13.2/junit-4.13.2.jar" -o "$work/junit.jar"
curl -fLsS --retry 3 "$maven/org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar" -o "$work/hamcrest.jar"
(cd "$work" && sha256sum -c <<'EOF'
8e495b634469d64fb8acfa3495a065cbacc8a0fff55ce1e31007be4c16dc57d3  junit.jar
66fdef91e9739348df7a096aa384a5685f4e875584cce89386a7a47251c4d8e9  hamcrest.jar
EOF
)

kotlin_src="$root/android/app/src/main/kotlin/com/hiddify/hiddify"
classpath="$android_jar:$work/junit.jar:$work/hamcrest.jar"
"$compiler" -classpath "$classpath" -include-runtime -d "$work/policy-tests.jar" \
  "$kotlin_src/bg/PreTunSso.kt" "$kotlin_src/bg/StartCommand.kt" "$kotlin_src/constant/Status.kt" \
  "$root/android/app/src/test/kotlin/com/hiddify/hiddify/bg/PreTunSsoTest.kt"
java -cp "$work/policy-tests.jar:$classpath" org.junit.runner.JUnitCore com.hiddify.hiddify.bg.PreTunSsoTest
