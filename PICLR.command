#!/bin/sh
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
exec java -jar "$ROOT/dist/PICLR.jar"
