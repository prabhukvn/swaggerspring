#!/usr/bin/env bash
# Builds target/local-smtp-server.jar. Uses Maven (with tests) when available, otherwise plain javac:
# the server has no dependencies, so a JDK 11+ is all that's needed.
set -euo pipefail
cd "$(dirname "$0")"
if command -v mvn >/dev/null 2>&1 && [[ "${SKIP_MAVEN:-}" != 1 ]]; then
	mvn -q package
else
	rm -rf target/classes && mkdir -p target/classes
	javac --release 11 -d target/classes $(find src/main/java -name '*.java')
	jar --create --file target/local-smtp-server.jar --main-class com.swagspring.smtp.Main -C target/classes .
fi
echo "Built $(pwd)/target/local-smtp-server.jar"
