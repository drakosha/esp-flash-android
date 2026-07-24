#!/usr/bin/env bash
# Собирает esptool-js в один IIFE-бандл для WebView: app/src/main/assets/esptool.bundle.js
#
# Бандл не хранится в репозитории — это сборочный артефакт стороннего пакета
# (esptool-js, Apache-2.0). Запустите скрипт один раз перед первой сборкой APK.
#
# Требуется node + npm (npx). Windows: см. README, там та же команда одной строкой.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/app/src/main/assets/esptool.bundle.js"
WORK="$ROOT/.esptool-build"

ESPTOOL_VERSION="${ESPTOOL_VERSION:-0.6.0}"

# ESPTOOL_SRC=/path/to/esptool-js — собрать из локального чекаута вместо npm
# (проверка своих патчей на железе до того, как их вмёржат в апстрим).
# Указывать корень репозитория, где после npm run build лежит lib/index.js.
if [ -n "${ESPTOOL_SRC:-}" ]; then
  ENTRY="$ESPTOOL_SRC/lib/index.js"
  if [ ! -f "$ENTRY" ]; then
    echo "ESPTOOL_SRC=$ESPTOOL_SRC: lib/index.js not found (run npm run build there)" >&2
    exit 1
  fi
  echo "-- using local esptool-js: $ESPTOOL_SRC"
else
  mkdir -p "$WORK"
  if [ ! -d "$WORK/node_modules/esptool-js" ]; then
    echo "-- installing esptool-js@$ESPTOOL_VERSION"
    (cd "$WORK" && npm install --no-package-lock --silent "esptool-js@$ESPTOOL_VERSION")
  fi
  ENTRY="$WORK/node_modules/esptool-js/lib/index.js"
fi

echo "-- bundling → app/src/main/assets/esptool.bundle.js"
npx --yes esbuild "$ENTRY" \
  --bundle --format=iife --global-name=esptool \
  --platform=browser --target=es2020 \
  --outfile="$OUT"

echo "-- done: $(du -h "$OUT" | cut -f1)"
