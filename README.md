# Viral Video Generator & Distributor

Automatically downloads trending short videos from Bluesky and Dailymotion, humanizes metadata using Groq AI, and distributes to multiple platforms.

## Platforms
YouTube · Instagram · Facebook · Dailymotion · Bluesky · Mastodon

## Quick Start

```bash
mvn clean package
./run.sh             # download + upload
./run.sh download    # download only
./run.sh upload      # upload only
./run.sh dashboard   # web dashboard at http://localhost:9090
```

## Scheduler (macOS launchd)

Runs automatically 3x/day between 8am–10pm, min 3h gap.

```bash
# Install
cp com.generator.smartrun.plist ~/Library/LaunchAgents/
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.generator.smartrun.plist

# Stop
launchctl bootout gui/$(id -u) ~/Library/LaunchAgents/com.generator.smartrun.plist
```

## Setup Required

1. `client_secrets.json` — Google OAuth (YouTube API)
2. `tokens/` — YouTube OAuth token (auto-generated on first run)
3. `.env` equivalents in `src/main/java/com/generator/config/AppConfig.java`

## Structure

```
src/                  Java source
run.sh                Main pipeline script
smart_run.sh          Scheduled runner with time/gap checks
rumble-upload.js      Rumble browser automation (inactive)
pom.xml               Maven build
```
