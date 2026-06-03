#!/usr/bin/env bash
# smart_run.sh — runs the pipeline intelligently
# - Runs 24/7, random gap (90-240 min) between scheduled runs
# - Manual runs (TTY or FORCE=1) skip all checks
# - Catch-up runs (CATCHUP=1) skip gap check but still respect budgets
# - If runs were missed (laptop closed), schedules catch-ups at random intervals
# - Tracks full run history in media/.run_history.json for future optimal scheduling

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
STATE_FILE="$SCRIPT_DIR/media/.run_state"
HISTORY_FILE="$SCRIPT_DIR/media/.run_history.json"
LOCK_FILE="$SCRIPT_DIR/media/.run_lock"
LOG_FILE="$SCRIPT_DIR/media/smart_run.log"

mkdir -p "$SCRIPT_DIR/media"

# Clean up lock file on exit
trap "rm -f '$LOCK_FILE'" EXIT

now=$(date +%s)
today=$(date +%Y-%m-%d)

# Read state: line1=date, line2=runs_today, line3=last_ts, line4=next_gap_min
if [ -f "$STATE_FILE" ]; then
    last_date=$(sed -n '1p' "$STATE_FILE")
    runs_today=$(sed -n '2p' "$STATE_FILE")
    last_ts=$(sed -n '3p' "$STATE_FILE")
    next_gap_min=$(sed -n '4p' "$STATE_FILE")
else
    last_date=""; runs_today=0; last_ts=0; next_gap_min=0
fi
[ -z "$next_gap_min" ] && next_gap_min=0
[ -z "$last_ts" ]      && last_ts=0
[ -z "$runs_today" ]   && runs_today=0

# Reset run counter on new day (gap/history logic uses epoch timestamps, no reset needed)
if [ "$last_date" != "$today" ]; then
    runs_today=0
fi

# Pick a random gap if none stored
[ "$next_gap_min" -le 0 ] && next_gap_min=$(( 90 + RANDOM % 151 ))

# Timestamped log — goes to terminal AND file
log() {
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] $1" | tee -a "$LOG_FILE"
}

# Append a run record to the history file
record_run() {
    local start_ts="$1" end_ts="$2" run_type="$3" success="$4" exit_code="$5" gap_min="$6"
    python3 - <<PYEOF 2>/dev/null
import json, os, datetime
path = '$HISTORY_FILE'
data = {'runs': []}
if os.path.exists(path):
    try: data = json.load(open(path))
    except: pass
if 'runs' not in data: data['runs'] = []
data['runs'].append({
    'ts':       $start_ts,
    'endTs':    $end_ts,
    'date':     datetime.datetime.fromtimestamp($start_ts).strftime('%Y-%m-%d'),
    'hour':     datetime.datetime.fromtimestamp($start_ts).hour,
    'runType':  '$run_type',
    'success':  $success,
    'exitCode': $exit_code,
    'gapMin':   $gap_min,
    'durSecs':  $end_ts - $start_ts,
})
with open(path, 'w') as f: json.dump(data, f, indent=2)
PYEOF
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

# ── Detect run type ───────────────────────────────────────────────────────────
if [ "${FORCE_BUDGET:-0}" = "1" ]; then
    RUN_TYPE="force"
    export MANUAL_RUN=0
    log "⚡ Force run — skipping all checks, processing all videos"
elif [ -t 0 ] || [ "${FORCE:-0}" = "1" ]; then
    RUN_TYPE="manual"
    export MANUAL_RUN=1
    log "👤 Manual run — skipping all checks"
elif [ "${CATCHUP:-0}" = "1" ]; then
    RUN_TYPE="catchup"
    export MANUAL_RUN=0
    log "🔄 Catch-up run"
else
    RUN_TYPE="scheduled"
    export MANUAL_RUN=0
fi

# ── Checks (not manual) ───────────────────────────────────────────────────────
if [ "$RUN_TYPE" != "manual" ] && [ "$RUN_TYPE" != "force" ]; then
    if [ "$(all_budgets_full)" = "true" ]; then
        log "✅ All platform budgets filled for today — skipping."
        exit 0
    fi

    # Gap check (skip for catch-up runs — they already waited their random delay)
    if [ "$RUN_TYPE" = "scheduled" ]; then
        secs_since=$(( now - last_ts ))
        gap_secs=$(( next_gap_min * 60 ))
        if [ "$last_ts" -gt 0 ] && [ "$secs_since" -lt "$gap_secs" ]; then
            mins_remaining=$(( (gap_secs - secs_since) / 60 ))
            log "⏳ Too soon (need ${next_gap_min}m gap, ~${mins_remaining}m remaining) — skipping."
            exit 0
        fi

        # How many gap windows were missed while laptop was closed?
        if [ "$last_ts" -gt 0 ] && [ "$next_gap_min" -gt 0 ]; then
            elapsed_min=$(( secs_since / 60 ))
            windows_missed=$(( elapsed_min / next_gap_min - 1 ))
            [ "$windows_missed" -lt 0 ] && windows_missed=0
        else
            windows_missed=0
        fi
    else
        windows_missed=0
    fi
fi

# ── Run ───────────────────────────────────────────────────────────────────────
if [ "$RUN_TYPE" = "scheduled" ] || [ "$RUN_TYPE" = "catchup" ]; then
    new_runs=$(( runs_today + 1 ))
    run_label="$RUN_TYPE run $new_runs today"
    echo "$RUN_TYPE" > "$LOCK_FILE"
else
    new_runs=$runs_today
    run_label="manual"
    echo "manual" > "$LOCK_FILE"
fi

log "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"
log "🚀 Starting $run_label ($today)"
log "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"

# Save run count now; keep old last_ts until success so failures don't block retries
printf "%s\n%s\n%s\n%s\n" "$today" "$new_runs" "$last_ts" "$next_gap_min" > "$STATE_FILE"

cd "$SCRIPT_DIR"

# Always download + upload — downloader skips already-cached postIds automatically
MODE="all"
log "📥 Downloading fresh trending videos…"
log "📤 Uploading to platforms…"

run_start=$now
./run.sh "$MODE" 2>&1 | while IFS= read -r line; do
    echo "[$(date '+%H:%M:%S')] $line" | tee -a "$LOG_FILE"
done

exit_code=${PIPESTATUS[0]}
run_end=$(date +%s)

log "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"
if [ $exit_code -eq 0 ]; then
    log "✅ Done — $run_label complete ($(( run_end - run_start ))s)."

    # New random gap for the next run
    new_gap=$(( 90 + RANDOM % 151 ))
    log "⏱  Next run gap: ${new_gap}m (~$(( new_gap / 60 ))h $(( new_gap % 60 ))m)"
    printf "%s\n%s\n%s\n%s\n" "$today" "$new_runs" "$run_end" "$new_gap" > "$STATE_FILE"

    # Record success in history
    record_run "$run_start" "$run_end" "$RUN_TYPE" "True" "$exit_code" "$next_gap_min"

    # Schedule catch-up runs for missed windows (cap at 3, staggered 15-45 min apart)
    if [ "$RUN_TYPE" = "scheduled" ] && [ "${windows_missed:-0}" -gt 0 ]; then
        catchups=$(( windows_missed > 3 ? 3 : windows_missed ))
        log "📅 Missed $windows_missed window(s) while away — scheduling $catchups catch-up run(s)"
        for i in $(seq 1 $catchups); do
            delay=$(( (15 + RANDOM % 31) * 60 * i ))
            log "   └ catch-up $i in $(( delay / 60 ))m"
            ( sleep "$delay" && CATCHUP=1 "$SCRIPT_DIR/smart_run.sh" ) &
            disown $!
        done
    fi
else
    log "⚠️  $run_label finished with exit code $exit_code — will retry on next scheduled check."
    # Record failure in history
    record_run "$run_start" "$run_end" "$RUN_TYPE" "False" "$exit_code" "$next_gap_min"
fi
log "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"

# Play sound notification when run finishes
afplay /System/Library/Sounds/Glass.aiff &
