#!/usr/bin/env bash
# Compile + run pure-Kotlin core tests on any JVM (no Android SDK needed).
# Domain/engine files have zero Android imports by design (§11.6 state model).
# Requires: JDK 17+ and kotlinc on PATH (or ~/work/kotlinc/bin/kotlinc).
set -euo pipefail
cd "$(dirname "$0")/.."

KOTLINC="${KOTLINC:-}"
if [ -z "$KOTLINC" ]; then
  if command -v kotlinc >/dev/null 2>&1; then KOTLINC=kotlinc
  elif [ -x "$HOME/work/kotlinc/bin/kotlinc" ]; then KOTLINC="$HOME/work/kotlinc/bin/kotlinc"
  else echo "kotlinc not found: install Kotlin compiler or set KOTLINC=/path/to/kotlinc" >&2; exit 2; fi
fi

OUT="$(mktemp -d)/core-test.jar"
"$KOTLINC" \
  app/src/main/java/com/filmcamera/domain/Film.kt \
  app/src/main/java/com/filmcamera/domain/FrameFit.kt \
  app/src/main/java/com/filmcamera/domain/Exposure.kt \
  app/src/main/java/com/filmcamera/domain/CameraUiState.kt \
  app/src/main/java/com/filmcamera/domain/DigitalSimDefaults.kt \
  app/src/main/java/com/filmcamera/domain/SpektraDevelop.kt \
  app/src/main/java/com/filmcamera/domain/JpegIcc.kt \
  app/src/main/java/com/filmcamera/domain/AppVersion.kt \
  app/src/main/java/com/filmcamera/engine/FilmEngine.kt \
  app/src/main/java/com/filmcamera/engine/SpektraCoreCache.kt \
  app/src/main/java/com/filmcamera/ui/viewer/ControlHelp.kt \
  app/src/main/java/com/filmcamera/ui/viewer/SpektraLayout.kt \
  core-test/CoreTestMain.kt \
  -include-runtime -d "$OUT"
java -jar "$OUT"
