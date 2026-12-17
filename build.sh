#!/bin/sh
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
CLASSES="$ROOT/build/classes"
JAR_DIR="$ROOT/dist"

rm -rf "$CLASSES"
mkdir -p "$CLASSES" "$JAR_DIR"
find "$ROOT/src/main/java" -type f -name '*.java' -print0 \
  | xargs -0 javac --release 17 -encoding UTF-8 -d "$CLASSES"
cp -R "$ROOT/icons" "$CLASSES/"
jar --create --file "$JAR_DIR/PICLR.jar" --main-class piclr.Main -C "$CLASSES" .
printf 'Built %s\n' "$JAR_DIR/PICLR.jar"
