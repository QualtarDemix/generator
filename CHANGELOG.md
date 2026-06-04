# Changelog

All notable changes to the viral video generator/distributor are recorded here.
Format: `[date time] area — what changed and why`

---

## 2026-06-04

### Config — Disabled Bluesky
- Commented out `BlueskyUploadService` instantiation and removed from `PLATFORM_LIMITS`.
- Removed from `DashboardMain` DAILY_LIMITS, PC map, vidPlats.
- Also fixed duplicate `bluesky` entry in `PLATFORM_LIMITS` left from previous edit.
- Active upload platforms: YouTube, Facebook, Instagram, Dailymotion.

---

### Config — Disabled OK.ru
- Commented out `OkRuUploadService` instantiation and uploader entry — Russian audience, no credentials, near-zero earnings potential.
- Removed from `PLATFORM_LIMITS`, `DashboardMain` DAILY_LIMITS and PC map.
- Code remains for future re-enable if credentials ever become available.

---

### Config — Removed Mastodon, disabled Bluesky
- Mastodon fully removed: commented out service instantiation, removed from `PLATFORM_LIMITS`, removed from `DashboardMain` DAILY_LIMITS, PC map, and vidPlats.
- Bluesky remains in PLATFORM_LIMITS but uploader is commented out (kept for potential future use).
- Active upload platforms: YouTube, Facebook, Instagram, Dailymotion, OK.ru.

---

### Config — Disabled Bluesky and Mastodon uploaders
- Commented out bluesky and mastodon from the uploaders map in `OrchestratorMain` — no monetization, not worth the slots.
- Both services remain in codebase, easy to re-enable.
- Active upload platforms: YouTube, Facebook, Instagram, Dailymotion, OK.ru.

---

## 2026-06-04

### Feature — Social channel links in Bluesky/Mastodon posts
- Bluesky and Mastodon post descriptions now automatically append YouTube, Facebook, and Instagram channel links as a traffic funnel.
- Added `YOUTUBE_CHANNEL_URL`, `FACEBOOK_PAGE_URL`, `INSTAGRAM_PAGE_URL` constants to `AppConfig.java` — fill these in with your actual channel URLs.
- `OrchestratorMain`: `withSocialLinks()` helper appends links only for bluesky/mastodon platforms, no other platforms affected.

---

## 2026-06-04

### Feature — OK.ru upload platform
- New `OkRuUploadService`: OAuth 2.0 authorization_code flow (localhost:8890 callback), MD5-based REST API signature (`session_secret = MD5(access_token + app_secret)`, `sig = MD5(sorted_params + session_secret)`), `video.getUploadUrl` → multipart upload → `video.edit`.
- Token persisted to `./media/okru_token.json` (same pattern as Dailymotion).
- `OrchestratorMain`: "okru" added to PLATFORM_LIMITS (10/day, 3/run) and uploaders map.
- `DashboardMain`: "okru" added to `DAILY_LIMITS` (10) and platform color map (`#f97e10` orange, domain `ok.ru`).
- `AppConfig`: OKRU constants added (`OKRU_APP_ID`, `OKRU_APP_KEY`, `OKRU_APP_SECRET`, `OKRU_TOKEN`).

**Credentials needed**: register app at https://ok.ru/devaccess, fill `OKRU_APP_ID`, `OKRU_APP_KEY`, `OKRU_APP_SECRET` in `AppConfig.java`. Scope required: `VIDEO_CONTENT`.

---

## 2026-06-04 17:10

### Config — Twitch client credentials set
- Filled in `CLIENT_ID` and `CLIENT_SECRET` in `TwitchApiService.java`.

---

## 2026-06-04 17:00

### Feature — Twitch clips as a new download source
- New `TwitchApiService`: client-credentials OAuth (no user login), fetches top 8 games, pulls top 20 clips per game from the last 7 days.
- Downloads via yt-dlp (same path as Bluesky). Clip URL from the API works directly.
- `Main.downloadViral()`: added "twitch" to download loop, cleanup (2-day), and title dedup.
- `Main.downloadViral()`: fixed another stale `dailyLimits` copy (still had bluesky=25, mastodon=15).
- `OrchestratorMain`: "twitch" added to pool builder and pre-flight check.
- `MediaDownloadService`: twitch download case → `downloadWithYtDlp`.
- Dashboard: "twitch" added to Downloads filter with Twitch purple (`#9146ff`) badge color in Today, History, and Downloads cards. Source URL links to `clips.twitch.tv`.

**Credentials needed**: set `CLIENT_ID` and `CLIENT_SECRET` in `TwitchApiService.java` — register a free app at dev.twitch.tv.

---

## 2026-06-04 16:40

### Fix — Bluesky uploads failing with "Failed to process video"
- **Root cause**: 4 Mbit/s × 175s ≈ 87 MB output — right at the 90 MB limit. Bluesky's processor consistently rejected these large files.
- **Bitrate**: reduced from 4M → **2M** (maxrate 2.5M, bufsize 4M). Max output now ~43 MB, well clear of the limit.
- **Profile**: changed from `high` → **main**. Bluesky's video processor has known compatibility issues with H.264 High profile.
- **Resolution cap**: capped width at 1920px; height scaled proportionally. Prevents oversized source videos from bloating the output.
- **`getVideoDimensions`**: added 10s timeout on `waitFor()` — same hanging bug as `probeDuration`.

---

## 2026-06-04 16:30

### Dashboard — Reddit now shows in all tabs
- Downloads tab filter was `['all','bluesky','dailymotion']` — added `'reddit'`.
- Reddit source badge was falling through to dailymotion blue in Today, History, and Downloads cards. Added Reddit orange (`#ff4500`) as the reddit color in all 3 places.
- Downloads filter dot also now shows Reddit orange for the reddit filter button.

---

## 2026-06-04 16:20

### Fix — orchestrator could get stuck indefinitely
- **`probeDuration` had no timeout**: `readAllBytes()` + `waitFor()` with no deadline. A corrupt or partially-downloaded file could hang ffprobe forever, blocking the entire run. Added a 10-second hard timeout — destroys the process and returns 0 if exceeded.
- **Consecutive failure spiral**: if a platform's API was down, the loop would retry every video in the pool with a delay before each attempt. Added a cap of **3 consecutive non-rate-limit failures per platform** — gives up after 3 and moves on.

---

## 2026-06-04 16:10

### Fix — manual runs now upload 1 video per platform (not 1 total)
- Removed the `IS_MANUAL && totalVideosProcessed >= 1` global cap that stopped the entire run after the first successful upload.
- Manual runs now behave the same as scheduled runs: each platform gets one attempt, the per-platform cap is enforced by `succeeded=true` breaking the inner pool loop.
- Removed the now-unused `totalVideosProcessed` variable.

---

## 2026-06-04 16:00

### Fix — manual run skip reason now shows "not attempted" instead of being blank
- Platforms not reached because the manual run already completed 1 upload now record "not attempted" as their skip reason, so the Why column is populated correctly.

---

## 2026-06-04 15:50

### Fix — platforms missing from platform summary in manual runs
- The `isManual && notAttempted` condition was hiding platforms that had no uploads/failures/skip-reasons AND were under budget. This caused `bluesky`, `dailymotion`, `facebook-video` and others to silently disappear from the summary.
- Removed the hiding logic entirely. All 8 platforms always appear in the summary — budget status is always relevant regardless of run type.

---

## 2026-06-04 15:40

### Orchestrator — cleaner manual run summary
- Platforms that were simply not reached in a manual run (because 1 upload already succeeded) are now hidden from the summary entirely — they were never attempted, there's nothing to explain.
- Previously they showed "– skipped: manual run limit" which was confusing noise.

---

## 2026-06-04 15:30

### Fix — DashboardMain had its own hardcoded DAILY_LIMITS (stale copy)
- `DashboardMain.DAILY_LIMITS` was a separate hardcoded map that was not updated when `OrchestratorMain.PLATFORM_LIMITS` changed — dashboard was displaying old budgets (bluesky=25, mastodon=15) regardless.
- Updated to match: bluesky=8, mastodon=6.

### Fix — "Why" column empty for platforms skipped by manual-run-limit
- When `IS_MANUAL && totalVideosProcessed >= 1` fired, the loop used `break`, leaving all subsequent platforms with no skip reason → empty "Why" column.
- Changed to `continue` after recording `"manual run limit"` as the skip reason, so every unprocessed platform shows the correct reason in the summary.
- Added fallback `"pool empty"` reason in `printPlatformSummary` for the case where a platform passed all gates but the video pool contained nothing.

---

## 2026-06-04 15:10

### Orchestrator — platform-first upload loop + least-uploaded-first sort
- **Architecture flip**: replaced video-first loop (iterate videos → pick platform) with a **platform-first loop** (for each platform → find best eligible video from the full pool).
- All ready videos from all sources are gathered into a single combined pool sorted by upload count (fewest uploads first), so under-served videos always get priority.
- On a non-rate-limit failure the loop automatically retries the next video in the pool for that platform rather than giving up.
- Humanization (Groq) and duration probing are cached by `downloadedFile` — at most one call per video per run even when the same video is evaluated for multiple platforms.
- **Why column now complete**: skip reasons are recorded inline for every per-video check, so every platform shows a reason in the summary regardless of which gate fired.
- Removed now-unused `runCounts` variable and `MIN_VIDEOS`/`MAX_VIDEOS` constants.

### Orchestrator — conservative daily limits for Bluesky and Mastodon
- **Bluesky**: reduced from 25/day → **8/day** (3 per run); 25/day looked like spam.
- **Mastodon**: reduced from 15/day → **6/day** (2 per run); same reasoning.

---

## 2026-06-04 14:05

### Orchestrator — unified per-run cap: 1 upload per platform for all run types
- All run types (manual, scheduled, force) now cap at **1 upload per platform per run**.
- Daily limit is respected by manual and scheduled runs; Force Run is the only type that bypasses it.
- Removed the separate `perRunMax` path — `PlatformConfig.perRunMax` is no longer consulted at runtime.

---

## 2026-06-04 13:55

### Orchestrator — fix: manual runs now respect daily budget limits
- **Bug**: manual runs bypassed the daily platform limit entirely (same path as Force Run), allowing uploads beyond the daily cap (e.g. instagram-reel going 4/3).
- **Fix**: daily limit is now enforced for all run types except Force Run. Only `FORCE_BUDGET=1` skips the daily ceiling. Manual runs still get the per-run cap of 1 upload per platform.

---

## 2026-06-04 13:48

### Dashboard — blue border for budget-exact platform cards
- Platform cards that have reached exactly their daily limit now show a solid blue border (matching the blue slot color), mirroring the amber border added for over-budget cards.

---

## 2026-06-04 13:36

### Dashboard — amber border no longer animates
- Over-budget platform cards now show a plain amber border instead of a pulsing glow animation.

---

## 2026-06-04 13:34

### Orchestrator — least-uploaded-first video ordering
- Replaced random video selection with a deterministic sort: videos are ordered by how many platform uploads they have accumulated (ascending). Videos with 0 uploads always process first.
- Removed random batch size (`MIN_VIDEOS`–`MAX_VIDEOS`). All ready videos from each source are now considered every run; per-run and daily caps remain the only volume controls.
- Manual runs still process exactly 1 video.

---

## 2026-06-04 13:22

### Orchestrator — skip-reason column in platform summary
- Platform summary now has a **Why** column showing the reason a platform was skipped or failed.
- Skip reasons are tracked throughout the candidate-filtering pipeline: `source platform`, `already uploaded`, `too long (Ns > Ms)`, `file too large (NMB)`, `previously failed`, `rate-limited until ...`, `daily budget-full`, `per-run cap reached`.
- Failed platforms show the first error message (truncated to 38 chars).
- All reasons accumulate across videos processed in the run so you see the full picture.

### Dashboard — amber glowing border for over-budget platform cards
- Platform cards in the Daily Budget section pulse with an amber glow when the platform has exceeded its daily limit.

### Dashboard — Stop Run and Force Run always visible
- **Stop** button is now always visible; disabled (greyed-out) when idle, enabled only during an active run. No longer disappears between runs.
- **Force Run** is no longer disabled when the scheduler is ON — it bypasses budget/schedule anyway so it stays available at all times. Only **Run Now** is disabled when the scheduler is running.

### Dashboard — run type breakdown in status bar
- Status bar now shows `N scheduled · N manual · N force today` instead of just `N runs today`. Counts are read from `media/.run_history.json`.

### Dashboard — reddit added to Downloads tab
- `downloadsJson()` was missing `"reddit"` from the source list. Reddit-sourced videos now appear in the Downloads tab alongside bluesky and dailymotion.

---

## 2026-06-04 13:11

### Orchestrator — PostId-based upload deduplication
- Every successful upload now writes the video's `postId` into a new `"uploadedPostIds"` section of `upload_log.json` alongside the existing filename-based entry.
- Before queuing a video for a platform, `isUploadedByPostId(postId, platform)` is checked — this catches re-downloaded files (new filename, same postId) that appear after the 2-day media cleanup cycle.
- The check respects legacy platform names and exclusive-sibling rules (e.g. youtube-short ↔ youtube-video) the same as the filename check.
- Pool pre-flight and the per-video candidate filter both use the new check.

### Orchestrator — YouTube sibling quota block
- When `youtube-short` or `youtube-video` hits a quota/rate-limit error, **both** variants are immediately marked blocked until midnight Pacific Time — they share the same Google Data API v3 daily quota, so there is no point attempting the sibling.
- Both blocking lines are logged: `⛔ [youtube-video] also blocked (shared YouTube API quota) until ...`

### Orchestrator — consolidated end-of-run platform summary
- Replaced the separate "This run:" upload list + "Daily budget:" bar with a single **Platform summary** table printed at end-of-run.
- Every platform appears in the table with two columns: **This run** (✓ N ok / ✗ N failed / ⛔ rate-limited → reset time / ● budget-full / – not attempted) and **Today's budget** ([###..] used/max).
- Startup still prints the quick budget snapshot so you can see the day's state before processing begins.

---

## 2026-06-04 12:xx

### Dashboard — Stop Run button
- New red **■ Stop** button appears in the control bar whenever a run is active (scheduled, manual, or force). Hidden when idle.
- Sends `POST /api/run/stop` → kills `OrchestratorMain`, `DownloadMain`, and `smart_run.sh` via `SIGTERM`, then deletes the lock file so the UI updates immediately.
- Button disables itself and shows "Stopping…" while the kill is in flight.
- `OrchestratorMain` registers a JVM shutdown hook on startup. When SIGTERM arrives, the hook logs partial results (uploads succeeded so far, failures, per-platform breakdown) before the process exits. Normal run completion sets a flag so the hook skips double-printing.

### Orchestrator — smart rate-limit detection and cooldown
- When an upload fails with a rate-limit/quota error (HTTP 429, `quotaExceeded`, `userRateLimitExceeded`, `too many requests`, etc.) the platform is marked blocked with a platform-specific reset time.
  - YouTube: midnight Pacific Time (API quota day boundary)
  - Dailymotion: midnight UTC
  - Facebook / Instagram / Bluesky: top of next hour
  - Mastodon: next 5 minutes
- Rate-limit state persisted in `upload_log.json` under `"rateLimits"`.
- Scheduler and manual runs skip rate-limited platforms and log `⛔ [platform] rate limited — skipping until YYYY-MM-DD HH:MM UTC`.
- Pool pre-flight shows `⛔ RATE-LIMITED (resets ...)` for blocked platforms.
- Force Run (`FORCE_BUDGET=1`) bypasses rate-limit blocks as before.

### Dashboard — Run Now / Force Run disabled when scheduler is ON
- When the scheduler is running, Run Now and Force Run buttons (and platform selectors) are disabled — manual runs are blocked while the scheduler is managing the pipeline.
- Turning the scheduler OFF immediately re-enables those controls.
- If a run finishes while the scheduler is still ON, the buttons stay disabled (previously they were re-enabled unconditionally).
- Stop Scheduler button remains enabled at all times so the user can always turn it off.

### Dashboard — run buttons visually disabled during active runs
- `setRunControlsDisabled(true)` was setting `el.disabled` but no CSS rule existed for the disabled state — buttons looked identical to enabled.
- Added `.btn:disabled,.btn-sm:disabled{opacity:0.45;cursor:not-allowed;pointer-events:none}` so Run Now, Force Run, and platform selector buttons grey out while a run is active.

### Bluesky — switched download to yt-dlp (fixes all download failures)
- Bluesky HLS playlist URLs from the API are signed CDN URLs that expire within seconds. ffmpeg was failing on every download because by the time the URL was used, it had expired.
- Switched to yt-dlp using the stable post URL: `https://bsky.app/profile/{handle}/post/{postId}`. yt-dlp resolves the current playlist internally.
- `MediaDownloadService.downloadVideos()`: bluesky source now calls `downloadWithYtDlp(bskyUrl, tmp, null)` instead of `downloadWithFfmpeg(v.getPlaylistUrl(), tmp)`.

### Downloader / Orchestrator — never stop on a single failure
- `MediaDownloadService.downloadVideos()`: each video's download + rename is wrapped in try-catch. A failed move, yt-dlp error, or any other exception logs `ERROR: <msg>` and continues to the next video.
- `OrchestratorMain`: each video's full processing block (humanize + upload loop) is wrapped in try-catch. An unexpected error (e.g. Groq API down, file missing) logs `[SKIP] <file> — <msg>` and moves on to the next video.

### Reddit — fix crash on download #2 (yt-dlp .tmp path rename)
- yt-dlp merge output (`--merge-output-format mp4`) appends `.mp4` to the output path when it doesn't already end in `.mp4`. Our temp file was `filename.mp4.tmp` → yt-dlp wrote `filename.mp4.tmp.mp4` → `Files.move` crashed with `NoSuchFileException`.
- Fixed: Reddit temp path is now `filename.dl.mp4` (ends in `.mp4`) so yt-dlp writes to exactly that path and the rename succeeds.

### Reddit — Chrome browser cookies (no manual export needed)
- Reddit always requires auth even for public posts — confirmed by testing.
- New `downloadReddit()` method handles Reddit's HLS+DASH streams: uses `--merge-output-format mp4` (the generic `best[ext=mp4]` format selector fails on Reddit's split streams).
- Auth priority: `./media/reddit_cookies.txt` if present → Chrome browser cookies (`--cookies-from-browser chrome`) as automatic fallback.
- No browser extension or manual export needed — Chrome cookies are read directly.

### Reddit — cookies file support for v.redd.it downloads (superseded above)
- v.redd.it videos require Reddit account auth even for public posts; yt-dlp cannot download them without credentials.
- Added `redditCookiesFile()` helper: checks for `./media/reddit_cookies.txt` and returns the path if present, else null.
- `MediaDownloadService.downloadVideos()`: reddit source calls `downloadWithYtDlp(v.getVideoUrl(), tmp, redditCookiesFile())`. If cookies file is absent, the download fails gracefully instead of crashing.
- `downloadWithYtDlp` signature updated to accept `String cookiesFile` (null = no `--cookies` arg).
- To enable Reddit downloads: export cookies via browser extension (e.g. "Get cookies.txt LOCALLY") while logged into Reddit, save to `./media/reddit_cookies.txt`.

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
