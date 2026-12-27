#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p build
for jar in "${JSON_JAR:-}" "${ZXING_JAR:-}"; do
  if [[ ! -f "$jar" ]]; then
    echo "Set JSON_JAR and ZXING_JAR to the dependency paths described in README.md." >&2
    exit 1
  fi
done

swiftc -O -module-cache-path build/modules macos/Identity.swift protocol/main.swift -o build/fixtures
deps="$JSON_JAR:$ZXING_JAR"
compiler=(kotlinc)
runtime=(-include-runtime)
if [[ -n "${KOTLIN_COMPILER_CP:-}" ]]; then
  compiler=(java -cp "$KOTLIN_COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-reflect)
  deps="$deps:${KOTLIN_STDLIB_JAR:?Set KOTLIN_STDLIB_JAR for the embedded compiler}"
  runtime=(-no-stdlib)
fi
"${compiler[@]}" -classpath "$deps" "${runtime[@]}" android/src/main/java/local/xfer/{Wire,TransferStats,PhoneProtocol}.kt protocol/Test.kt protocol/Proof.kt -d build/tests.jar
java -cp "build/tests.jar:$deps" local.xfer.ProofKt | build/fixtures | java -Xmx32m -cp "build/tests.jar:$deps" local.xfer.TestKt
swiftc -module-cache-path build/modules macos/{Identity,Wire,Device,Upload}.swift protocol/Devices.swift -o build/device-tests
build/device-tests
