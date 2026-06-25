#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
# run.sh — viral video downloader + orchestrator

# Ensure Homebrew and standard bins are on PATH — launchd strips the environment
export PATH="/opt/homebrew/bin:/opt/homebrew/sbin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin:$PATH"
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

if [ ! -f "$JAR" ] || find "$SCRIPT_DIR/src" -name "*.java" -newer "$JAR" | grep -q .; then
    echo "=== Building... ==="
    mvn package -q -DskipTests
fi

MODE="${1:-all}"

# Manual/Force run: skip sleeps for TTY, MANUAL_RUN=1, or FORCE_BUDGET=1
if [ -t 0 ] || [ "${MANUAL_RUN:-0}" = "1" ] || [ "${FORCE_BUDGET:-0}" = "1" ]; then
    IS_MANUAL=true
else
    IS_MANUAL=false
fi


download() {
    echo "=== Downloading viral videos ==="
    if [ "$IS_MANUAL" = false ]; then
        SLEEP_SEC=$(( RANDOM % 300 ))
        echo "Sleeping ${SLEEP_SEC}s before download..."
        sleep "$SLEEP_SEC"
    fi
    $JAVA -cp "$JAR" com.generator.DownloadMain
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
    BUDGET_FLAG=""
    [ "${FORCE_BUDGET:-0}" = "1" ] && BUDGET_FLAG="-Dforce.budget=true"
    $JAVA $MANUAL_FLAG $TARGET_FLAG $BUDGET_FLAG -cp "$JAR" com.generator.OrchestratorMain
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
