#!/bin/sh
# tools/build.sh out.jar [net.bin] : engine jar for testing
set -e
cd "$(dirname "$0")/.."
d=$(mktemp -d)
javac -nowarn --release 8 -d "$d" src/javarda/*.java
mkdir -p "$d/openings" && cp openings/*.tsv "$d/openings/"
cp "${2:-net/nn.bin}" "$d/nn.bin"
jar cfe "$1" javarda.Uci -C "$d" .
rm -rf "$d"
