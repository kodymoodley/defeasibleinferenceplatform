#!/usr/bin/env bash
# Regenerates oracle/golden/*.json from oracle/corpus/*.ofn using the legacy DIP code, and
# compares the legacy code with the expected answers in a test-cases folder
# (oracle/legacy-vs-expected.txt).
# Usage: bash oracle/run.sh [test-cases-dir]   (default: test-cases in this repository)
# Needs JDK 25 (JAVA_HOME) and Maven. Run from anywhere.
set -euo pipefail

tests="$(cd "${1:-$(dirname "$0")/../test-cases}" && pwd)"
cd "$(dirname "$0")/.."
mvn -B -q -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/cp.txt

sep=":"; [[ "${OS:-}" == "Windows_NT" ]] && sep=";"
# Inside Protégé only Protégé's own OWLAPI (owlapi-osgidistribution) is visible; the transitive
# owlapi-distribution jar clashes with it on a flat classpath, so leave it out.
deps=$(tr "$sep" '\n' < target/cp.txt | grep -v 'owlapi-distribution' | paste -sd "$sep" -)
cp="target/classes${sep}${deps}"

rm -rf oracle/build
javac -d oracle/build -cp "$cp" $(find oracle/src -name '*.java')
# Guice 4 inside OWLAPI 4 defines classes reflectively; modern JDKs need this opened.
run() { java --add-opens java.base/java.lang=ALL-UNNAMED -cp "oracle/build${sep}${cp}" "$@"; }

run net.za.cair.dip.oracle.GoldenOutputGenerator oracle/corpus oracle/golden
run net.za.cair.dip.oracle.LegacyCaseRunner "$tests" oracle/legacy-vs-expected.txt
