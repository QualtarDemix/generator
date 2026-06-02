#!/usr/bin/env bash
# smart_run.sh — runs the pipeline intelligently
# - Runs whenever platform budgets remain; min 3h gap between scheduled runs; only 8am–10pm
# - Manual runs (TTY or FORCE=1) always execute regardless of time/gap
# - Every line timestamped, shown in terminal AND saved to log

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
STATE_FILE="$SCRIPT_DIR/media/.run_state"
LOCK_FILE="$SCRIPT_DIR/media/.run_lock"
LOG_FILE="$SCRIPT_DIR/media/smart_run.log"

MIN_GAP_HOURS=3
START_HOUR=8
END_HOUR=22

mkdir -p "$SCRIPT_DIR/media"

# Clean up lock file on exit
trap "rm -f '$LOCK_FILE'" EXIT

now=$(date +%s)
today=$(date +%Y-%m-%d)
hour=$(date +%-H)

# Read state: line1=date, line2=runs_today, line3=last_ts
if [ -f "$STATE_FILE" ]; then
    last_date=$(sed -n '1p' "$STATE_FILE")
    runs_today=$(sed -n '2p' "$STATE_FILE")
    last_ts=$(sed -n '3p' "$STATE_FILE")
else
    last_date=""; runs_today=0; last_ts=0
fi

# Reset counter on new day
if [ "$last_date" != "$today" ]; then
    runs_today=0; last_ts=0
fi

# Timestamped log — goes to terminal AND file
log() {
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] $1" | tee -a "$LOG_FILE"
}

# Budget-full check — skip if every platform has reached its daily limit
all_budgets_full() {
    python3 -c "
import json, datetime, sys
try:
    today = datetime.date.today().isoformat()
    log = json.load(open('$SCRIPT_DIR/media/upload_log.json'))
    counts = log.get('daily', {}).get(today, {})
    limits = {'youtube-short':3,'youtube-video':2,'instagram-reel':3,'facebook-reel':3,'facebook-video':2,'dailymotion':12,'bluesky':25,'mastodon':15}
    print('true' if all(counts.get(p,0) >= lim for p,lim in limits.items()) else 'false')
except:
    print('false')
" 2>/dev/null
}

# Detect manual vs automated run (TTY = manual terminal, or FORCE=1 from dashboard)
if [ -t 0 ] || [ "${FORCE:-0}" = "1" ]; then
    MANUAL=true
    export MANUAL_RUN=1
    log "👤 Manual run — skipping time/gap checks"
else
    MANUAL=false
    export MANUAL_RUN=0
fi

# --- Checks (automated only) ---
if [ "$MANUAL" = false ]; then
    if [ "$hour" -lt "$START_HOUR" ] || [ "$hour" -ge "$END_HOUR" ]; then
        log "⏰ Outside active window (${START_HOUR}:00–${END_HOUR}:00), skipping."
        exit 0
    fi

    if [ "$(all_budgets_full)" = "true" ]; then
        log "✅ All platform budgets filled for today — skipping."
        exit 0
    fi

    hours_since=$(( (now - last_ts) / 3600 ))
    if [ "$last_ts" -gt 0 ] && [ "$hours_since" -lt "$MIN_GAP_HOURS" ]; then
        log "⏳ Too soon (${hours_since}h since last run, need ${MIN_GAP_HOURS}h), skipping."
        exit 0
    fi
fi

# --- Run ---
# Only scheduled runs increment the counter (for display); manual runs don't
if [ "$MANUAL" = true ]; then
    new_runs=$runs_today
    run_label="manual"
    echo "manual" > "$LOCK_FILE"
else
    new_runs=$(( runs_today + 1 ))
    run_label="scheduled run $new_runs today"
    echo "scheduled" > "$LOCK_FILE"
fi

log "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"
log "🚀 Starting $run_label ($today)"
log "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"

# Save state (timestamp always updated; run count only for scheduled)
printf "%s\n%s\n%s\n" "$today" "$new_runs" "$now" > "$STATE_FILE"

cd "$SCRIPT_DIR"

# First run of the day → download fresh videos + upload
# Subsequent runs → upload only from existing pool
if [ "$runs_today" -eq 0 ]; then
    MODE="all"
    log "📥 First run of the day — downloading fresh videos + uploading"
else
    MODE="upload"
    log "📤 Using today's downloaded videos — uploading only"
fi

./run.sh "$MODE" 2>&1 | while IFS= read -r line; do
    echo "[$(date '+%H:%M:%S')] $line" | tee -a "$LOG_FILE"
done

exit_code=${PIPESTATUS[0]}

log "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"
if [ $exit_code -eq 0 ]; then
    log "✅ Done — $run_label complete."
else
    log "⚠️  $run_label finished with exit code $exit_code."
fi
log "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"

# Play sound notification when run finishes
afplay /System/Library/Sounds/Glass.aiff &
