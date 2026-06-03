# Changelog

All notable changes to the viral video generator/distributor are recorded here.
Format: `[date time] area — what changed and why`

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
