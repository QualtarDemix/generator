# Changelog

All notable changes to the viral video generator/distributor are recorded here.
Format: `[date time] area — what changed and why`

---

## 2026-06-04 00:xx

### Reddit — switched from JSON API to RSS (no auth required)
- Reddit's public `.json` API returns 403 even with correct User-Agent; OAuth app creation blocked by reCAPTCHA on Reddit's prefs page.
- Switched `RedditApiService` to use Atom RSS feeds (`reddit.com/r/{sub}/top.rss`) — no credentials, no app registration needed.
- Filters entries by extracting the `[link]` URL from RSS content HTML; only keeps native v.redd.it videos.
- yt-dlp downloads via the post permalink (handles audio+video merge for v.redd.it).
- Subreddit list updated: dropped `videos` (mostly YouTube links), added `funny`.

### Reddit — new video source
- New `RedditApiService`: fetches top-of-day videos from 8 subreddits: `nextfuckinglevel`, `PublicFreakout`, `interestingasfuck`, `Unexpected`, `maybemaybemaybe`, `AnimalsBeingBros`, `WatchPeopleDieInside`, `funny`.
- 1.2s delay between subreddit requests to respect Reddit's rate limit.
- Filters: `is_video=true` (native v.redd.it hosted), `over_18=false`. Sorts by engagement score.
- 1.2s delay between subreddit requests to respect Reddit's rate limit.
- `MediaDownloadService`: reddit videos downloaded via yt-dlp (v.redd.it separates audio/video tracks).
- `Main.downloadViral()`: reddit added to source loop, title dedup pool, and 2-day cleanup.
- `OrchestratorMain`: reddit pool included in pre-flight check and upload source loop.

---

## 2026-06-03 22:xx

### run.sh — Force Run starts immediately (no sleep)
- Force Run was setting `MANUAL_RUN=0` so `run.sh` treated it as scheduled and slept up to 8 min before starting. Fixed: `IS_MANUAL=true` when `FORCE_BUDGET=1` so download and upload sleep is skipped.

### Force Run — 1 video per platform per run; correct in-progress label
- Force Run and Run Now both cap each platform at **1 upload per run**. Different videos can go to different platforms, but no platform receives more than 1 video in a single manual/force run.
- Budget filter replaced: `IS_MANUAL || FORCE_BUDGET` → `runCounts.get(p) >= 1` (skip platform if already used this run). Scheduled runs still use `perRunMax` from config.
- Dashboard status bar shows "⚡ Force Run in progress…" in amber when a force run is active (lock file contains `force`).
- Force Run button shows "⚡ Force Run in progress..." while running.

### Force Run — now processes all videos like a scheduled run (not 1-video manual)
- **Root cause**: Force Run was setting `FORCE=1` → `MANUAL_RUN=1` → `IS_MANUAL=true` → only 1 video processed total. With source exclusion + exclusive siblings (youtube-short blocks youtube-video), only ~4 platforms got coverage out of 8.
- **Fix**: Force Run no longer sets `FORCE=1`. Instead sets only `FORCE_BUDGET=1`. `smart_run.sh` detects `FORCE_BUDGET=1` as a new `force` run type — skips all gap/budget checks but sets `MANUAL_RUN=0` so the orchestrator processes all videos like a scheduled run.
- Run Now still sets `FORCE=1` → `MANUAL_RUN=1` → 1 video only.

### Orchestrator — fixed duplicate uploads to same YouTube/Facebook channel (in-loop re-check)
- **Root cause**: candidates list is built once before the upload loop. After uploading to `youtube-short`, `youtube-video` was still in the list — the EXCLUSIVE sibling check only ran at candidates-build time, not inside the loop. Same issue for `facebook-reel` / `facebook-video`. Force Run exposed this because it bypasses per-run caps that previously masked it.
- **Fix**: added `isUploaded` re-check at the top of the upload loop. If a previous upload in the same loop marked a sibling as uploaded, that platform is skipped immediately.

### Orchestrator — pool pre-flight check before uploads
- Before any upload starts, prints per-platform eligibility: how many videos are available vs how many are still needed for today's budget.
- Each video is checked against all filters: already uploaded, too long (duration), too large (Mastodon 95 MB), previously failed on that platform, source exclusion.
- Status shown per platform: `✓` (enough), `⚠ SHORT` (fewer eligible than needed), `⚠ NONE` (nothing available). Breakdown of why videos were excluded shown inline.
- Respects `forcePlatforms` — only shows selected platforms when a platform filter is active.

### Orchestrator — Mastodon file size pre-check
- Mastodon rejects videos > 95 MB. Was attempting upload and failing with an error. Now checks file size before adding Mastodon to candidates — skipped pre-emptively with log message `Skipping mastodon — file is X MB (> 95 MB limit)`.

### Orchestrator — Bluesky skip previously-failed videos
- Some Dailymotion videos (unusual encoding) pass ffmpeg re-encode but fail Bluesky's `JOB_STATE_SCANNED → JOB_STATE_FAILED` processing pipeline. Were being retried on every run indefinitely.
- Added `hasFailed(videoFile, platform)` to `SimpleTracker`. If a video has previously failed on Bluesky, it is permanently skipped for that file.

### Orchestrator — platform selection restricts to selected platforms only
- `TARGET_PLATFORMS=bluesky` was adding forced platforms to the front of the candidates list but still uploading to all other available platforms.
- Fixed: when `forcePlatforms` is set, candidates list starts from only those platforms instead of all uploaders. Entire forced-platform re-add block removed.

### Dashboard — per-slot bar coloring (success/fail per upload)
- Budget bar now renders individual slots (one per daily limit slot) instead of one solid block. Each slot is independently colored: success = green/blue/amber, failed = red, empty = dark grey.
- Java `/api/stats` now returns `todaySequence` — ordered array of `"ok"/"fail"` per platform, built by merging upload + failure timestamps and sorting chronologically.
- `platCard()` JS rewritten to render individual slot `div`s with a 2px gap between them.

### Bluesky — fixed service token `lxm` claim
- Service token was requested with `lxm=app.bsky.video.uploadVideo`. Bluesky's video service requires `lxm=com.atproto.repo.uploadBlob`. Fixed — Bluesky uploads now succeed.

---

## 2026-06-03 17:xx

### Orchestrator — duration-aware platform assignment
- **Root cause**: Dailymotion trending includes 5–30 min videos. These were being assigned to `youtube-short` (60s max), `instagram-reel` (90s max), `facebook-reel` (60s max) — uploads would fail or silently truncate.
- Added `PLATFORM_MAX_SECS` map: `youtube-short=60`, `instagram-reel=90`, `facebook-reel=60`. Long-form platforms have no cap.
- OrchestratorMain reads `durationSeconds` from metadata. For Bluesky videos (API doesn't report duration), falls back to `ffprobe` on the downloaded file.
- Candidates list filtered: short-form platforms removed if video duration exceeds their limit.
- Duration unknown (0) → all platforms allowed (Bluesky viral clips are always short).
- Forced platforms also respect duration limits (except in Force Run mode).
- Logs: `Duration: Xs` and `Skipping N short-form platform(s) — video is Xs`.

---

## 2026-06-03 16:xx

### Dashboard — Force Run button (bypasses daily budget)
- New ⚡ Force Run button (amber/orange) next to Run Now. Ignores daily upload limits — useful when budget is filled but you still want to push.
- Dashboard passes `force_budget=1` query param → `runNow()` sets `FORCE_BUDGET=1` env var → `run.sh` passes `-Dforce.budget=true` → OrchestratorMain skips `dailyMax` check.
- Log shows `⚡ FORCE_BUDGET=true — daily limits bypassed` at run start.

### Instagram — re-encode video before upload (fixes error 2207076)
- Was serving raw downloaded video directly to Instagram. Error 2207076 = unsupported video format.
- Now re-encodes to H.264/AAC/yuv420p/faststart (max 60s, 3 Mbit/s) before serving via ngrok — same approach as Bluesky.
- Added `resolveBin()` helper for launchd PATH compatibility.
- Temp file cleaned up in `finally` block.

### Dashboard — consistent card grid format across all tabs
- Today and History tabs now use the same `card` grid style as Uploads, Downloads, and Failures.
- Replaced `history-row` blocks inside both tabs with `<div class="grid">` + `.card` components.
- Downloads columns now show source badge, title, author, engagement, upload status badges — identical to Downloads tab cards.

---

## 2026-06-03 15:xx

### Dashboard — Failures tab restored, badge moved, consistent tab format
- **Failures tab restored** alongside new Uploads tab (user: "don't replace failures tab just a new upload tab").
- Failure count badge moved from Uploads tab to Failures tab.
- Failures tab uses same format as Uploads/Downloads: date filter chips + platform sidebar + card grid with red left border.
- `switchTab()` now resets `activeFailureDateFilter` alongside other filters.
- `render()` routes `failures` → `renderFailures()`.

### Bluesky — fixed token audience (again)
- After fixing to `did:web:video.bsky.app`, getting new error: audience should be the user's PDS DID.
- `getServiceToken()` now derives PDS DID from `pdsUrl`: `"did:web:" + pdsUrl.replace("https://", "")`.
- Trailing slashes stripped to avoid malformed DIDs.

### Orchestrator — final log message shows succeeded + failed counts
- Was: `Done. Total uploads this run: X`
- Now: `Done. X succeeded · Y failed`

---

## 2026-06-03 14:xx

### Dashboard — Uploads tab, Downloads date grouping, inline failures
- **New Uploads tab** replaces the separate Failures tab. Shows every upload attempt (success + failure) grouped by date with date filter chips. Green border = success, red border = failed with exact error reason.
- **Downloads tab** now groups by date with date chips (Today always visible). Failed downloads (no file saved) shown with red left border + error message.
- **Today tab** shows failures inline in the Uploads column — red border, platform badge, error reason. Summary shows `X downloaded · Y uploaded · Z failed`.
- New `/api/activity` backend endpoint merges `upload_log` successes + failures into a single date-grouped feed.

### Dashboard — scheduler-aware Next Run display
- "Next Run" stat and run status bar now show `—` / `Scheduler OFF` when launchd job is not running, instead of showing a meaningless countdown.

### Humanizer — light editing instead of full rewrite
- Was rewriting titles/descriptions from scratch. Now keeps original text intact (max 20% changed), original hashtags always preserved, adds 2-3 trending tags only if they fit. One small engagement tweak per post rotated from 6 options. Temperature 1.0 → 0.5.

### Description styles — 16 varied formats (later reverted to light-edit approach above)
- Added 16 style variants covering fragments, voice note, reddit tone, bullets, true crime, deadpan, hot take, breaking news, etc. Reverted in favour of lighter editing since videos are already viral.

---

## 2026-06-03 13:14

### Downloader — skip already-downloaded videos (no more re-downloads)
- `MediaDownloadService.downloadVideos()` now loads existing `metadata.json` before starting.
- If a video's `postId` already appears in metadata **and** the file still exists on disk, it is skipped (message: `Skipping #N: <postId> (already have <file>)`).
- The updated metadata is still written at the end, so rank ordering reflects the current API response while preserving existing file paths.

### Downloader / Bluesky — fixed binary not found under launchd
- launchd runs with a minimal PATH that excludes `/opt/homebrew/bin`, so `ffmpeg`, `ffprobe`, and `yt-dlp` were not found, causing every download run to fail silently with "FFmpeg not found".
- Added `resolveBin(name)` helper in both `MediaDownloadService` and `BlueskyUploadService`: checks `/opt/homebrew/bin/` then `/usr/local/bin/` before falling back to bare name. Works correctly both under launchd and in a terminal session.

---

## 2026-06-03 13:07

### Orchestrator — fixed duplicate uploads to same YouTube/Facebook channel
- **Root cause**: `isUploaded()` only matched exact platform names and legacy names. If a video was uploaded as `youtube-short`, checking `isUploaded(file, "youtube-video")` returned false, so the same video got uploaded again as a regular video — appearing twice on the channel.
- **Fix**: added `EXCLUSIVE` map: `youtube-short` ↔ `youtube-video` and `facebook-reel` ↔ `facebook-video` block each other. Once a video is uploaded to either variant of a platform's channel, the sibling variant is skipped.
- Same video can still go to completely different platforms (Bluesky, Dailymotion, etc.).

## 2026-06-03 13:02

### Dashboard — platform filter works on downloads, all badges are clickable links
- **Platform filter (left sidebar) now filters downloads** by which platforms the video was uploaded to, instead of hiding all downloads when a filter is active.
- **Download source badge is now a clickable link** to the original post:
  - Bluesky: `bsky.app/profile/{handle}/post/{postId}`
  - Dailymotion: original `videoUrl` from metadata
- **Upload platform badges are now clickable links** to the actual uploaded video on each platform (YouTube, Dailymotion, Bluesky, etc.). Works in both History and Downloads tabs.
- Downloads API (`/api/downloads`) updated: `uploadedTo` changed from array of strings to array of `{platform, url}` objects so upload URLs are available client-side. `sourceUrl` field added per entry.

---

## 2026-06-03 12:54

### Scheduling — randomised gaps, catch-up runs, 24/7 operation
- **Removed time window** (was 8am–10pm only). Pipeline now runs at any hour.
- **Random gap** between runs: 90–240 minutes, re-randomised after every successful run so upload patterns are unpredictable to platforms.
- **Catch-up on laptop wake**: calculates how many gap windows were missed while the laptop was closed. Schedules up to 3 catch-up runs in the background, staggered 15–45 min apart. Catch-ups skip the gap check but still respect daily budget limits.
- **Failed runs no longer block retries**: `last_ts` is only stamped on success. A failed run retries on the next hourly launchd check rather than waiting a full gap.
- **Run types**: `scheduled`, `catchup`, `manual` — each tracked separately.

### Run history tracking (`media/.run_history.json`)
- Every run (success or failure) appends a record with: timestamp, end timestamp, date, hour-of-day, run type, success bool, exit code, gap used (min), duration (secs).
- Intended for future analysis to find optimal upload hours per platform.

### Dashboard — history tab redesign
- History tab now shows **Downloads (left) and Uploads (right) side-by-side** per day instead of stacked. Easier to see what was downloaded vs what got published each day.
- **Date filter chips** added above history content — click any date to narrow the view.
- `nextRunTs` in the stats API now uses the actual stored random gap instead of a hardcoded 3h.

### Bluesky — fixed service token audience (root cause of frequent failures)
- Service token was being requested with `aud=did:web:<user-pds>` and `lxm=com.atproto.repo.uploadBlob`. Video uploads go to `video.bsky.app`, not the user's PDS, so the token was rejected.
- Fixed to `aud=did:web:video.bsky.app` + `lxm=app.bsky.video.uploadVideo`. This was the root cause of most Bluesky upload failures.

---

## 2026-06-02 11:27

### Dashboard — bar chart and quota display
- Red failure segments always visible in the bar even when platform is at or over quota.
- Bar turns blue at exact budget, yellow when over budget.
- Platform selector added for targeted manual runs.
- Accurate status messaging based on real-time budget state.
- Fixed Today tab showing empty due to timezone mismatch (UTC vs local date).

## 2026-06-02 10:50

### Upload fixes (found during live testing)
- Dailymotion: fixed NPE in upload response handling.
- Bluesky: improved error detail in exception messages; added per-platform run summary.
- Mastodon: fixed HTTP/2 connection reset error.
- Facebook: fixed null pointer in upload response parsing.
- Varied description format per video to reduce content duplication flags.
- Real hashtags now passed to Dailymotion and Bluesky (was sending empty string).

## 2026-06-02 00:41

### History tab
- Redesigned Today and History tabs for clarity.
- Fixed re-upload bug where already-uploaded videos could be queued again.

### Platform changes
- Removed `instagram-video` (only reels supported).
- Reverted source-exclusion removal; increased Dailymotion download limit.
- Fixed Bluesky: allow source platform videos to be uploaded to same platform; cap video duration to avoid size limit.
- Increased Dailymotion download limit.

---

## 2026-06-01 21:43

### Initial build
- Initial commit: viral video downloader + multi-platform uploader.
- Platforms: YouTube Shorts, YouTube Videos, Instagram Reels, Facebook Reels, Facebook Videos, Dailymotion, Bluesky, Mastodon.
- Split YouTube into Shorts + regular videos to maximise daily API quota.
- Dashboard at `localhost:9090` with Today, History, Downloads, Failures, Log tabs.
- `smart_run.sh` with launchd integration, budget-based skip logic, manual/scheduled run detection.
