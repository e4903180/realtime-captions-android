#!/usr/bin/env bash
# Builds the transcriber the first time (needs JDK 17+), then runs it with all arguments.
#   transcribe/run.sh 影片.mp4 [選項]      （選項見 transcribe/run.sh --help）
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(dirname "$here")"
bin="$here/build/install/captions-transcribe/bin/captions-transcribe"
newest_src="$(find "$here/src/main" "$root/pc/src/main/kotlin/tw/captions/pc/engine" "$root/core/src/commonMain" -type f -newer "$bin" 2>/dev/null | head -1 || true)"
if [ ! -x "$bin" ] || [ -n "$newest_src" ]; then
  echo "建置轉錄工具（第一次約 1～3 分鐘）…" >&2
  cd "$root"
  if ! ./gradlew -q -PcoreOnly=true :transcribe:installDist >&2; then
    echo "建置失敗，改用 Maven Central 的備用位置再試一次…" >&2
    ./gradlew -q -PcoreOnly=true --init-script "$here/maven-mirror.gradle" :transcribe:installDist >&2
  fi
  cd - >/dev/null
fi
# sherpa-onnx's native code prints each model's settings; leave those (and the JVM's notes) out.
exec "$bin" "$@" 2> >(grep --line-buffered -v -E '^(/home/runner/work/sherpa-onnx|VadModelConfig\(|SpeakerEmbeddingExtractorConfig\(|Picked up )' >&2)
