#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# run.sh — viral video downloader + orchestrator
#
# Usage:
#   ./run.sh            (download + upload — full pipeline)
#   ./run.sh download   (download only)
#   ./run.sh upload     (upload only, uses existing ./media/viral-reels/)
#   ./run.sh short      (generate original YouTube Short from scratch)
# ─────────────────────────────────────────────────────────────────────────────

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR="$SCRIPT_DIR/target/generator-fat.jar"
JAVA="${JAVA_HOME:-$(dirname $(which java)/..)/..}/bin/java"
JAVA="java"

cd "$SCRIPT_DIR"

if [ ! -f "$JAR" ]; then
    echo "JAR not found. Building..."
    mvn clean package -q
fi

MODE="${1:-all}"

# Manual run: TTY or MANUAL_RUN=1 from smart_run.sh / dashboard
if [ -t 0 ] || [ "${MANUAL_RUN:-0}" = "1" ]; then
    IS_MANUAL=true
else
    IS_MANUAL=false
fi

DOWNLOAD_MARKER="$SCRIPT_DIR/media/.downloaded_today"

already_downloaded_today() {
    [ -f "$DOWNLOAD_MARKER" ] && [ "$(cat "$DOWNLOAD_MARKER")" = "$(date +%Y-%m-%d)" ]
}

download() {
    if already_downloaded_today; then
        echo "=== Skipping download — already downloaded today ==="
        return 0
    fi
    echo "=== Downloading viral videos ==="
    if [ "$IS_MANUAL" = false ]; then
        SLEEP_SEC=$(( RANDOM % 300 ))
        echo "Sleeping ${SLEEP_SEC}s before download..."
        sleep "$SLEEP_SEC"
    fi
    $JAVA -cp "$JAR" com.generator.DownloadMain
    mkdir -p "$SCRIPT_DIR/media"
    date +%Y-%m-%d > "$DOWNLOAD_MARKER"
}

upload() {
    echo "=== Running orchestrator ==="
    if [ "$IS_MANUAL" = false ]; then
        SLEEP_SEC=$(( 60 + RANDOM % 180 ))
        echo "Sleeping ${SLEEP_SEC}s before upload..."
        sleep "$SLEEP_SEC"
    fi
    MANUAL_FLAG=""
    [ "$IS_MANUAL" = true ] && MANUAL_FLAG="-Dmanual=true"
    TARGET_FLAG=""
    [ -n "${TARGET_PLATFORMS:-}" ] && TARGET_FLAG="-Dtarget.platforms=${TARGET_PLATFORMS}"
    $JAVA $MANUAL_FLAG $TARGET_FLAG -cp "$JAR" com.generator.OrchestratorMain
}

case "$MODE" in
    download)
        download
        ;;
    upload)
        upload
        ;;
    short)
        echo "=== Generating original Short ==="
        $JAVA -cp "$JAR" com.generator.Main
        ;;
    dashboard)
        echo "=== Starting Upload Dashboard on http://localhost:9090 ==="
        $JAVA -cp "$JAR" com.generator.DashboardMain
        ;;
    all|*)
        download
        upload
        ;;
esac
