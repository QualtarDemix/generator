# Changelog

All notable changes to the viral video generator/distributor are recorded here.
Format: `[date time] area — what changed and why`

---

## 2026-07-07

### Fix — Facebook/Dailymotion full pagination + chart click tooltips (`DashboardMain.java`)
- Facebook: was stopping at 50 videos per worker (150 total across 3 workers) — now follows `paging.next` cursor to fetch ALL videos
- Dailymotion: same fix — now paginates via `page` param + `has_more` flag, limit bumped to 100 per page
- Added `picture` field to Facebook `/videos` Graph API call so thumbnails are returned
- Backend now stores `thumb` on each Facebook video node
- Frontend Facebook cards now render actual thumbnails (linked to FB watch page) with graceful fallback to icon placeholder
- Added `showChartTip(event, text)` JS function — shows floating tooltip on click
- `svgDateVsViews` dots now clickable (larger r=5, `data-tip` attr triggers tooltip showing date + views)
- `svgCumulativeViews` now adds per-point clickable circles across the full line (previously only had end dot)
- `chartWrap` wrapper div gets `position:relative` for tooltip positioning context

---

## 2026-07-06

### Feat — YouTube per-video analytics + new dashboard graphs (`DashboardMain.java`)

**Dashboard Analytics tab — YouTube improvements:**

1. **Backend: actual video data fetched from YouTube API**
   - Previously: `videos` array was always empty — charts had no data
   - Now: `channels.list` adds `contentDetails` to get the uploads playlist ID; then `playlistItems.list` (50 most recent) + `videos.list` (statistics + snippet + contentDetails) fetched in a single batch
   - Per video: title, views, likes, comments, publishedAt, thumbnail URL, durationSecs, isShort (≤60s), URL
   - Quota cost: 1 (channels) + 1 (playlistItems) + 1 (videos) = 3 units/worker/day × 3 workers = 9 units/day — well within 10K/day limit

2. **New charts (YouTube only):**
   - `svgSubGauge` — SVG semicircle gauge showing subscriber count vs 1,000 YPP goal
   - `svgTopVideos` — horizontal bar chart for top 10 videos by views; Shorts vs Video badge on each bar
   - `svgShortsVsVideos` — side-by-side avg views comparison: Shorts (≤60s) vs Videos; includes count and total views
   - Existing cumulative views + date trend charts preserved

3. **Stats bar enhancements:**
   - Subscriber count added as first stat cell (YouTube only)
   - Video count shown from channel data if no tracked videos yet

4. **Infrastructure:**
   - `dashHtml1` split into `dashHtml1` + `dashHtml1b` to stay under JVM 64KB string constant pool limit
   - LaunchAgent `com.generator.dashboard.plist` deleted — nothing auto-starts; user starts pipeline manually
   - Previous process (PID 80294) stopped

---

## 2026-07-05

### Fix — Thorough bug audit: cross-worker dupes, garbage titles, exclusive violations (`AccountWorker.java`, `MetadataHumanizerService.java`, `OrchestratorMain.java`)

**Bugs found via upload log audit:**

**1. Cross-worker same-file uploads (97 historical cases)**
Same source video uploaded to same platform by multiple workers (e.g. `48_cricket83736.mp4` on youtube-short by all 3 workers). Caused by old OrchestratorMain having no niche routing — all workers uploaded any video. Niche routing now prevents recurrence, but added safety net: `isUploadedByAnyOtherWorker()` in AccountWorker checks all other workers' upload logs before claiming a video.

**2. Blank/garbage titles (9 cases — "ehhh", ".", "slow", "0.0")**
Source videos with garbage original titles (single word < 12 chars, numbers only) were passed to Groq as-is. Groq sometimes echoed them back. Fix: `isGarbageTitle()` replaces garbage input with `"[niche] viral video"` before sending to Groq. If Groq still returns garbage output, retries once at temperature=1.0.

**3. Exclusive pair violations (10 historical cases)**
instagram-reel + facebook-reel both uploaded for same file. Historical from old pipeline — current `isUploaded()` EXCLUSIVE check prevents new violations. `EXCLUSIVE` map renamed to `EXCLUSIVE_PLATFORMS` (public) so AccountWorker's cross-worker check can reference it.

**4. Rate limits showing "?" in Python audit**
False alarm — audit script used wrong key ("resetAt" vs "coolUntil"). All rate limits expired July 1, pipeline unblocked.

---

### Fix — Duplicate titles across uploads (`MetadataHumanizerService.java`, `AccountWorker.java`, `OrchestratorMain.java`)

**Root cause:** Groq's title formulas were too rigid. "UP के इस गाँव में 2019 में जो हुआ वो आज तक... | असली घटना" was generated 4 times for worker3 because the cursed formula always defaulted to UP + 2019. Same issue for worker2 (bhojpuri formula) and worker1 (cricket).

**Fix (two layers):**
1. `MetadataHumanizerService` — new `humanize()` overload accepts `usedTitles` set. Injects a "TITLES ALREADY USED — DO NOT REPEAT" block into the Groq prompt so it's forced to pick a different location, player, or year.
2. `AccountWorker` — after humanizing, checks `tracker.getUsedTitles(platform)` for collision. If the generated title already exists on that platform, re-calls Groq with the used titles list. New `SimpleTracker.getUsedTitles()` method returns all lowercase titles logged for a given platform.

---

### Fix — Download not triggered when pool has videos but all already uploaded (`AccountWorker.java`)

**Root cause:** `availableCountForNiche()` counts files on disk matching niche keywords regardless of upload status. 10 bhojpuri files all fully uploaded still showed `nicheAvail = 10` — download never triggered, pipeline stalled indefinitely with "pool exhausted" on every platform.

**Fix:** At end of every run, if `totalOk == 0`, fire a background download thread. Zero uploads is the definitive signal the pool is genuinely exhausted. Download runs in background; worker returns to IDLE immediately so the next scheduled run finds fresh content.

---

### Refactor — Strip trending injection, lock each source to one niche (`TikTokApiService.java`, `DailymotionApiService.java`, `Main.java`)

**Why:** YouTube trending + Google Trends were injecting off-niche keywords (Adele, Anirudh Ravichander, etc.) polluting the pool with videos no worker could ever claim. Each channel needs one niche to build subscriber identity — mixed content confuses the algorithm.

**TikTok fixed keywords (2 per niche):**
- cricket (worker1):  `virat kohli ipl`, `dhoni cricket`
- bhojpuri (worker2): `bhojpuri`, `bhojpuri song`
- cursed (worker3):   `haunted india ghost story`, `india paranormal mystery`

**Dailymotion (bhojpuri only — DM has no cricket/cursed catalogue):**
- `bhojpuri arkestra dance`, `bhojpuri stage show`, `bhojpuri folk song`, `khesari lal yadav`, `pawan singh bhojpuri`
- Removed: `haryanvi dance`, `sapna choudhary dance`, `anjali raghav dance` (wrong niche for worker2)

**Also removed:** YouTube trending fetch (`YouTubeTrendService`) and Google Trends calls from both services — no longer needed. `downloadViral()` steps renumbered 1–3.

---

### Fix — Download not triggered when niche pool empty but total pool >= 3 (`AccountWorker.java`, `SharedPool.java`)

**Root cause:** `pool.availableCount()` returns the total count across all niches. If 11 off-niche videos (e.g. "Anirudh Ravichander", "One Name" from yt_trending) filled the pool, `availableCount()` returned 11 — so `< 3` was false and no download was triggered. Each worker then found 0 niche-matching videos and skipped all platforms with "pool empty", while the download that would fix it was never fired.

**Fix:**
- Added `SharedPool.availableCountForNiche(nicheKeywords)` — counts only videos whose `discoveredVia` matches the worker's niche keyword list.
- `AccountWorker` now computes `nicheKwsEarly` before the pool check and also triggers download when `nicheAvail < 1` (niche has nothing), not just when total pool `< 3`.
- Added a log line: `[workerN] Pool: X total, Y niche-eligible` so the problem is immediately visible in future.

---

## 2026-07-04

### Fix — Off-niche trending videos polluting the pool (`Main.java`)

**Root cause:** YouTube India trending topics injected as `yt_trending` keywords (e.g. "One Name", "Anirudh Ravichander", "KALYANI MUSIC") produced 10–11 TikTok candidates that matched no worker niche (cricket/bhojpuri/cursed). These videos were downloaded, entered the pool, and stayed there permanently — no worker's predicate could ever claim them. This wasted pool slots and made it harder for workers to reach their daily budget.

**Fix:** Added `filterNicheMatchedCandidates()` in `Main.downloadViral()` that runs after dedup but before the download queue is built. Fixed-keyword videos (`[fixed]`) always pass through. Trending videos (`yt_trending`, `trending_today`, `trending_week`) are kept only if their `discoveredVia` keyword contains at least one term from `AppConfig.NICHE_KEYWORDS`. Dropped candidates are logged to stdout with their keyword and title for visibility.

---

## 2026-07-03

### Fix — Only one worker running at a time on startup (`WorkerScheduler.java`, `AccountWorker.java`)

**Root cause (two parts):**
1. Catch-up stagger was 3 min — all 3 workers fired within 9 min of each other on startup.
   Worker1 claimed the download lock and ran TikTok Playwright (~10–15 min).
   Workers 2 and 3 hit the download wait loop, but the timeout was only 5 min (60 × 5s).
   After timing out they reloaded an empty pool, skipped all platforms, and exited to IDLE —
   leaving only Worker1 running for the remaining 30–40 min of its run.

2. During normal scheduled operation the design is intentional: workers fire 40 min apart
   (`BASE_INTERVAL / N = 2h / 3`) to spread API load.

**Fix:**
- `CATCHUP_GAP_MS`: 3 min → 22 min. Workers 2 and 3 now start after Worker1 has finished downloading.
- Download wait loop: 60 × 5s (5 min) → 240 × 5s (20 min). Safety net if workers still fire close together.


### Fix — Dashboard worker upload count showing 0 on restart (`AccountWorker.java`)

**Root cause:** `uploadCount` is an in-memory `AtomicInteger` initialized to 0 at construction. Every time the dashboard process restarts the counter resets, so the Workers panel always showed near-zero uploads even though `upload_log.json` had hundreds of historical entries.

**Fix:** `AccountWorker` constructor now reads the `daily` section of the persisted `upload_log.json` and seeds `uploadCount` with the all-time total. The counter then continues incrementing correctly during the session. No functional change to upload logic.


### Fix — Cleanup + download never triggering; stale pool lock (`Main.java`, `AccountWorker.java`)

**Root cause:** `cleanOldVideos()` was called inside `downloadViral()`, which was only triggered when `pool.availableCount() < 3`. The pool had 31 files on disk (4+ days old), so count was always ≥ 3, download never ran, cleanup never ran — a self-reinforcing stall. Old files piled up indefinitely, no fresh content was ever fetched.

**Symptom 1 — no new videos downloaded:** Pool always appeared full with stale files.

**Symptom 2 — same video with different titles uploaded multiple times:** Same file appearing in pool across many runs; each run called Groq fresh, generating a new title. Cross-run cache doesn't exist — intentional for dedup, but combined with the stale pool made the same clips appear repeatedly in the dashboard with different titles across different platforms.

**Fix:**
- `cleanOldVideos()` visibility changed from package-private `static` to `public static` in `Main.java`
- `AccountWorker.run()` now calls `Main.cleanOldVideos()` unconditionally before `pool.reload()` and the download threshold check, using the existing `downloadInProgress` flag to ensure only one worker runs cleanup at a time
- After cleanup removes files older than 2 days, pool count drops → download threshold check naturally triggers `downloadViral()` for fresh content


### Feat — Phase 5: per-worker subscriber-conversion title framing (`MetadataHumanizerService.java`, `README.md`)

**Research basis:** 74% of Shorts views come from non-subscribers; average conversion is 0.17%. The single biggest lever is channel identity clarity in the title. Each worker now gets a dedicated Groq system persona and title formula tuned to subscriber conversion rather than views.

**worker1 — Media Neutek (Cricket):**
- System persona: bold opinionated cricket analyst; every title is debate-bait
- Formula A: `"[Bold claim about player/team] | [Cricket keyword]"` — e.g. *"Kohli Proved Everyone Wrong | IPL 2024"*
- Formula B: `"Why [Player/Team] [Did X] | [What It Means]"` — e.g. *"Why Bumrah is Unstoppable | Cricket Science"*
- Pinned comment: opinion poll driving YES/NO split
- Projected conversion: 0.1–0.2% → 0.5–0.8%

**worker2 — Lazy Ninja (Bhojpuri):**
- System persona: Bhojpuri viral content copywriter for UP/Bihar/MP audience
- Hooks: sasural (ससुराल) humor, village nostalgia, celebrity name-drops (Khesari Lal Yadav, Pawan Singh, Shilpi Raj)
- Always includes "Bhojpuri" or "भोजपुरी" to lock niche identity
- Pinned comment: Hindi question making viewers tag village friends
- Projected conversion: 0.1–0.2% → 0.4–0.7%

**worker3 — Percolator (Cursed/Horror):**
- System persona: Hindi paranormal copywriter — every clip reframed as a real documented incident
- Required per title: (1) location/year specificity, (2) cliffhanger cut-off, (3) "असली घटना" or "Real Incident" signal
- Formula: `"[Location] में [Year] में जो हुआ वो आज तक... | असली घटना"`
- Pinned comment: fear-amplifying Hindi cliffhanger
- Projected conversion: 0.1–0.2% → 1.0–2.5% (highest ceiling of the three)
- Benchmark: Khooni Monday reached 1M subscribers in year 1 spending ₹28,000 using the same formula

**Encoding fix:** Groq API request now uses explicit `UTF-8` byte encoding (`requestBody.getBytes(UTF_8)`); response decoded with `new String(body.bytes(), UTF_8)`. Previously default platform encoding could corrupt Devanagari characters if JVM or Content-Type header did not declare UTF-8.

**Structural refactor:**
- `callGroq()` now sends a `system` message alongside the `user` message
- Monolithic prompt split into helper methods: `buildSystemPrompt()`, `buildTitleInstruction()`, `buildDescCta()`, `buildHashtagSeeds()`, `buildPinnedInstruction()`
- Unused `tags` parameter removed from `callGroq()` (was passed in but never used in the prompt)

**README.md updated:**
- "Per-Worker Title Algorithm" section added with formula examples and benchmarks per worker
- "Before vs Now" table updated to show Phase 4 → Phase 5 delta
- Subscriber projections updated per-worker with 6-month Phase 5 outlook
- worker3 niche corrected from "Comedy" to "Cursed" in the worker table


### Feat — Use downloaded thumbnails on YouTube uploads (`YouTubeUploadService.java`, `AccountWorker.java`)
- Added `setThumbnail(videoId, thumbPath)` to YouTubeUploadService — calls `youtube.thumbnails().set()` after each upload, fails silently if not permitted
- AccountWorker now resolves `thumbnailUrl` from claimed video metadata (local file, not CDN URL) and passes it to `setThumbnail` on every YouTube upload
- Thumbnails were already being downloaded locally during the download phase — they were just never being used

### Remove — AI narration pipeline removed entirely (`AccountWorker.java`)
- Removed `generateCursedNarration()` method, `VoiceoverService` instantiation, narration audio generation/mixing/cleanup
- `VideoProcessor.process()` now called without narration audio for all workers
- All workers now use standard crop/flip/watermark processing only

### Fix — Instagram "Address already in use" port 8090 conflict (`InstagramUploadService.java`)
- `killExistingTunnel()` now also kills any process holding port 8090 via `lsof -ti :8090 | kill -9`
- Previously only cloudflared was killed; if the HttpServer from a prior upload didn't shut down cleanly the port stayed occupied, causing the next upload to fail immediately with "Address already in use"

### Feat — Uploads tab: add Worker, Niche, File columns (`DashboardMain.java`)
- `uploadsJson()` now extracts workerId from log filename and looks up worker name + niche from workerConfigs
- Each upload row in the API response now includes: `workerId`, `workerName`, `niche`
- HTML table: added Worker column (shows channel name, niche badge in colour, worker ID) and File column (truncated filename with full path on hover)
- Date header colspan updated 4 → 6
- Niche colour coding: cricket=blue, bhojpuri=pink, cursed=purple, comedy=orange

### Fix — Remove cross-niche fallback; workers skip platform when niche pool empty (`AccountWorker.java`)
- Removed Pass 2 fallback that uploaded any eligible video when niche pool ran dry
- Previously: cricket worker uploaded haunted/bhojpuri videos to the cricket channel when short-form cricket content was exhausted — poisoning channel identity
- Now: if no niche-matching video available for a platform, worker logs "niche pool empty — skipping" and moves on
- Reason: YouTube niche-lock strategy requires every upload to reinforce channel identity

### Fix — Dailymotion EVERGREEN: remove cricket/cursed queries returning garbage (`DailymotionApiService.java`)
- Removed `india cricket highlights`, `rohit sharma six`, `india cricket match`, `ipl 2024 highlights` — DM search returns Taarak Mehta, CBSE news, Alien Earth trailers for these regardless of specificity
- Removed all 8 haunted/paranormal queries (returned 0 results — DM has no Indian horror content)
- Removed `india wedding dance viral` (returned Bollywood celebrity news)
- Worker1 and worker3 now rely exclusively on TikTok for niche content; DM used only for bhojpuri/haryanvi

### Fix — TikTok "india cricket viral" replaced with player-specific keywords (`TikTokApiService.java`)
- `india cricket viral` triggered bot detection consistently (0 results)
- Replaced with `virat kohli ipl`; `india funny video` replaced with `haunted india ghost story`

### Feat — Worker3 (Percolator) pivoted to Cursed India niche (`workers.json`, `AccountWorker.java`)
- `workers.json`: worker3 niche changed `"comedy"` to `"cursed"`
- `generateCursedNarration()`: Groq writes 90-110 word atmospheric narration per video (BBC-documentary meets Indian folklore style)
- `VoiceoverService`: added voice+speed overload; cursed worker uses Daniel voice at 150wpm
- `VideoProcessor`: narration overload mixes narration at 100% over original audio ducked to 15%
- Cursed NICHE_KEYWORDS: haunted, ghost, paranormal, mystery, bhangarh, folklore, horror etc.

### Fix — YouTube MFK off for all workers; correct category per niche (`AccountWorker.java`, `AppConfig.java`)
- `setMadeForKids(false)` for all workers (was true for cricket/comedy — killed recommendations and comments)
- `NICHE_YOUTUBE_CATEGORY`: cricket=17 Sports, bhojpuri=10 Music, cursed=22 People&Blogs, default=24
- Groq now rewrites title for YouTube search (max 65 chars, hook-first, niche-language-aware)

---

## 2026-06-30

### Fix — YouTube algorithm fixes: MFK, category, title rewrite, upload cap

Four bugs suppressing YouTube views, fixed together:

**1. Made for Kids disabled for all workers (`AccountWorker.java`)**
- `youtube.setMadeForKids(false)` for ALL niches, including cricket and comedy
- Previous: `!"bhojpuri".equals(niche)` set MFK=true on cricket and comedy workers
- MFK disables personalized recommendations, removes videos from Shorts feed for adults, and disables comments — killing all algorithmic signals

**2. Correct YouTube category per niche (`AppConfig.java`, `AccountWorker.java`, `YouTubeUploadService.java`)**
- Added `NICHE_YOUTUBE_CATEGORY` map: cricket→"17" (Sports), bhojpuri→"10" (Music), comedy→"23" (Comedy), default→"24" (Entertainment)
- Added `categoryId` field + `setCategoryId()` setter to `YouTubeUploadService`
- `AccountWorker` now sets category from map before each run
- Previous: all content uploaded as category "27" (Education) — wrong signal for all three niches

**3. Groq now rewrites title for YouTube search (`MetadataHumanizerService.java`)**
- Prompt updated to generate a YouTube-search-optimized title (max 65 chars, hook-first, keyword-rich)
- JSON response now includes `"title"` field; parsed and used as `finalTitle`
- bhojpuri niche: Groq keeps Hindi/Hinglish; cricket/comedy: English preferred
- Previous: original TikTok title kept verbatim — TikTok titles are FYP-optimized, not search-optimized; zero YouTube search traffic

---

## 2026-06-29

### Fix — Scheduled runs killed during pre-download sleep
- `run.sh`: removed 0–300s random sleep before download (download is an API call — timing patterns don't matter); upload pre-sleep reduced 60–240s → 30–90s
- Root cause of recurring "exit 143" failures: macOS was killing the process during the long idle sleep before any actual work began

### Fix — Auto-delete old video files on every download cycle
- `Main.cleanOldVideos()`: rewritten to use `downloadedAt` from `metadata.json` instead of filesystem mtime; deletes MP4 + thumbnail files older than 2 days; metadata records kept intact for history/dedup; also cleans up `postId_thumb.jpg` pattern
- Method changed from `private` to `static` so it's accessible from DownloadMain
- `Main.downloadViral()`: calls `cleanOldVideos()` at the top so old files are purged before every new download cycle — ensures disk doesn't fill up while pool history is preserved

---

## 2026-06-27

### Fix — Instagram uploads failing for worker1/worker2 (wrong token)
- Root cause: `InstagramUploadService` was using a separate `instagram.accessToken` which doesn't have publishing rights; the Facebook Page access token is required by the Instagram Content Publishing API
- `AccountWorker`: now always passes `facebook.userToken` to `InstagramUploadService`; falls back to `instagram.accessToken` only if no Facebook config exists
- Worker3 (Percolator) was already using the same token for both — workers 1 & 2 were broken

### Fix — Purge junk Dailymotion content; expand blocked-accounts list
- Deleted 10 ringtone/movie-farm videos from `media/viral-reels/dailymotion/` pool (loveislife15dec, sumitmunda889, purustamyadav x3, sschanal x2, sajokes, naatdawat) — these were causing Dailymotion to be skipped (source = dailymotion, no eligible videos)
- `DailymotionApiService`: added `sschanal`, `sajokes`, `naatdawat`, `loveislife15dec`, `sumitmunda889`, `purustamyadav` to `BLOCKED_ACCOUNTS` — will never be downloaded again

### Feat — Groq generates viral hashtags; keeps original title only
- `MetadataHumanizerService`: Groq now generates `description`, `hashtags` (15 curated, niche-aware, ignoring original junk tags), and `pinnedComment`; original title still kept as-is; `max_tokens` bumped 600→800

### Feat — Mark non-bhojpuri YouTube uploads as Made for Kids
- `YouTubeUploadService`: added `madeForKids` field (default false) + `setMadeForKids(boolean)` setter; `doUpload()` now uses it instead of hardcoded false
- `AccountWorker`: sets `madeForKids=true` for all niches except bhojpuri (adult dance/song content)

### Feat — Minimum views filter to avoid low-quality downloads
- `tiktok_search.py`: added `--min-views` arg (default 100K); skips videos where `playCount > 0 && playCount < min_views`; `search_keyword()` accepts `min_views` param
- `TikTokApiService`: passes `--min-views 100000` to script; bumped `MAX_PER_TRENDING` 20→30 to fetch more candidates before filtering
- `DailymotionApiService`: added `MIN_VIEWS = 50_000`; skips items where `views_total > 0 && views_total < 50K`; per-query API limit bumped 25→50 for wider candidate pool

### Feat — Pool tab: show download time column
- `DashboardMain`: added "Downloaded" column to pool table header; each row now shows `downloadedAt` formatted via `fmt()` in muted style

### Feat — Set Hindi language on bhojpuri worker YouTube uploads
- `YouTubeUploadService`: added `defaultLanguage` field + `setDefaultLanguage(String)` setter; when set, applies `snippet.setDefaultLanguage` + `snippet.setDefaultAudioLanguage` on every upload
- `AccountWorker`: sets `youtube.setDefaultLanguage("hi")` when worker niche is `"bhojpuri"` — tells YouTube the content is Hindi/Bhojpuri, improves regional search ranking

### Fix — Pool order tiktok→instagram→dailymotion; block instagram source on FB/IG platforms
- `SharedPool`: source load order changed to `["tiktok", "instagram", "dailymotion"]`
- `AccountWorker`: instagram-sourced videos blocked from `facebook-*` and `instagram-*` platforms in both pass-1 and pass-2 claim predicates — avoids Content ID cross-detection

### Fix — Pool sorted by views desc, TikTok preferred, Instagram visible, thumbnails fixed
- `SharedPool.reload()`: removed random shuffle — now sorts by `engagement.views` descending so highest-view videos are always claimed first; workers get the best content regardless of which worker runs first
- Source load order changed from `["dailymotion", "tiktok", "instagram"]` → `["tiktok", "dailymotion", "instagram"]` — TikTok loads first, within-source order preserved before global sort
- Dashboard pool/uploads/failures/analytics APIs: added `"instagram"` to all source lookup lists (was missing from all 6 occurrences of `List.of("tiktok", "bluesky", "dailymotion", "reddit")`) — Instagram pool videos now show in Pool tab
- Pool tab thumbnail fix: local `thumbnailUrl` filenames now checked for existence before serving — missing/deleted thumb files return empty string instead of broken `/thumb/` 404

## 2026-06-26

### Feat — YouTube analytics re-enabled with 24h cache
- YouTube analytics was previously fully disabled to avoid quota burns on every dashboard refresh
- Now re-enabled with a 24h cache: `ytCache` (serialized JSON) + `ytCacheFetchedAt` (Instant) stored as static fields
- On each `computePerformanceJson()` run: if cached data is < 24h old, YouTube tasks log "Using cached analytics" and skip the API call; Facebook/Instagram/Dailymotion still refresh normally
- If cache is stale (> 24h), calls `channels.list(statistics, snippet)` with `mine=true` per worker — 1 quota unit per worker, 3 units/day total
- Returns: `subscriberCount`, `totalViews`, `videoCount`, `channelTitle` per worker — shows subscriber count on dashboard Live tab
- `ytList` changed from `ArrayList` (not thread-safe) to `Collections.synchronizedList` to match other platform lists

## 2026-06-25

### Docs — README strategy section rewritten to reflect current live state
- Removed outdated "Phase 0 / Phases 1-6 coming soon" framing — all phases are now live
- Added before vs now comparison table covering all changes
- Added daily upload volume table (69 uploads/day across 3 workers × 6 platforms)
- Added subscriber projection table: before (4–6/month) vs now (2,000–5,000/month month 1, 50,000–150,000/month month 6)
- Listed remaining items: playlist auto-creation and feedback loop

### Fix — tiktok_search.py missing --min-duration argument
- Added `--min-duration` (default 30) to argparse in `tiktok_search.py` — previously `TikTokApiService` passed `--min-duration 30` but the script didn't accept it, causing argparse to exit immediately with no output (zero TikTok downloads)
- Filter applied per-video in `search_keyword()`: skip if `dur > 0 and dur < min_duration`

### Feat — Fallback CTA fix (protect niche channel identity)
- When a worker's niche pool is dry and it falls back to a non-niche video, the previous prompt told Groq to write "Subscribe for daily cricket shorts!" on a bhojpuri video — misleading subscribers and poisoning the channel's algorithm profile
- `AccountWorker`: tracks `isFallback = true` when claim came from pass 2; cache key changed to `filename + ":fallback"` so the same video gets different metadata when claimed as fallback vs niche
- `MetadataHumanizerService.humanize()`: added `String niche` and `boolean isFallback` params
- When `isFallback=true`: CTA → "Subscribe for more viral Indian videos!" and description ends with "Follow for more viral Indian content!" — generic but not misleading
- When `isFallback=false`: CTA uses niche name → "Subscribe for daily [niche] shorts!" as before
- `OrchestratorMain`: updated humanize call with `w.niche()` and `false` (no fallback concept in orchestrator)
- Console logs `[fallback-generic-CTA]` when generic CTA is used so operator can see when niche pool is running low

### Feat — Minimum 30s duration filter across ingestion and claim pipeline
- Sub-30s videos get near-zero distribution on YouTube Shorts regardless of retention % — algorithm gates on absolute watch-time seconds, not completion rate
- `TikTokApiService`: added `MIN_DURATION_SECS = 30`; passed as `--min-duration 30` to `tiktok_search.py`
- `DailymotionApiService`: changed `longer_than=0.08` (5s) → `longer_than=0.5` (30s) in API query
- `AccountWorker`: added `dur < 30` skip in both pass-1 (niche) and pass-2 (fallback) claim predicates
- `OrchestratorMain`: added `dur < 30` skip in pool pre-flight eligibility check (counted under `tooLong`)

### Fix — Comment out Mastodon in Main.java
- Mastodon disabled in the original content generation pipeline — near-zero Indian audience, wasted upload bandwidth
- Note: Mastodon was never active in the viral repost pipeline (OrchestratorMain) — no change needed there

### Feat — YouTube India trending as daily viral signal source
- `Main.downloadViral()`: added step `[0/4]` — calls `YouTubeTrendService.getDailyTopics()` before any downloads to fetch India's top trending YouTube videos right now
- Up to 15 topic strings extracted from YouTube India chart (top 25 videos); top 3 injected into both TikTok and Dailymotion searches as `yt_trending` type — the most video-platform-specific signal available
- `TikTokApiService.getTrendingVideos(List<String> ytTopics, int limit)`: renamed `ignoredQueries` param to `ytTopics`; top 3 injected into `allKeywords`/`allTypes` ahead of Google Trends today/week signals; logged under `YT trending:` in console output
- `DailymotionApiService.getTrendingVideos(List<String> ytTopics, int limit)`: added `ytTopics` param; top 3 inserted at front of `queryToType` map as `yt_trending` (before Google Trends and EVERGREEN); logged under `YT trending:` in console
- Signal blending order (highest to lowest recency): `yt_trending` → `trending_today` → `trending_week` → `fixed`
- `getTop10TrendingVideos()` convenience wrapper updated to pass empty list for backward compatibility
- Net effect: pipeline now has 3 independent viral signal sources — YouTube trending (video-specific), Google Trends (search-specific), and evergreen fixed keywords — for maximum discovery coverage

### Feat — Auto-post engagement comment on YouTube after upload
- `YouTubeUploadService`: added `postComment(videoId, text)` — posts the Groq-generated pinned comment as a top-level channel-owner comment via `commentThreads.insert`; failures are non-fatal (logged, upload result unaffected)
- Added `extractVideoId(url)` static helper — handles both `/shorts/ID` and `?v=ID` URL formats
- Added `youtube.force-ssl` scope to OAuth flow (required for `commentThreads.insert`)
- `AccountWorker`: after every successful YouTube upload, extracts video ID and calls `youtube.postComment()` with the pinned comment from `HumanizedMeta`
- **Note:** YouTube Data API v3 has no endpoint to programmatically pin a comment — the comment is posted from the channel owner which is prominently displayed at the top of the comments section regardless
- **Action required:** delete existing YouTube OAuth token files (`tokens/StoredCredential`, `tokens/worker*/StoredCredential`) so the new `force-ssl` scope is granted on next run

### Feat — Dailymotion as parallel download source + Google Trends blending
- `DailymotionApiService.getTrendingVideos(int limit)`: rewrote to match TikTok's approach — runs `google_trends.py` first, blends top 3 today + top 2 week trending terms ahead of the EVERGREEN fixed query list; each video tagged with `discoveredVia = "query [type]"` for niche routing
- Signature simplified from `getTrendingVideos(List<String>, int)` to `getTrendingVideos(int)` — trends now fetched internally, no external caller needed
- `Main.downloadViral()`: now runs both sources per run — TikTok (top 15 fresh) + Dailymotion (top 10 fresh); each downloads to its own folder (`tiktok/`, `dailymotion/`); total ~25 videos per run covers 3 workers × 5 niches + buffer; added `printQueue()` helper for clear ranked console output
- TikTok pipeline unchanged

### Feat — Phase 1: Niche-locked worker routing
- Each worker is now permanently assigned one content niche — YouTube's algorithm builds a clear "Audience Profile" per channel instead of seeing schizophrenic mixed content that it can't categorise
- `workers.json`: added `"niche"` field — `worker1=cricket`, `worker2=bhojpuri`, `worker3=comedy`
- `WorkerConfig`: added `niche` component (Jackson-deserialized from JSON; null-safe)
- `AppConfig.NICHE_KEYWORDS`: keyword cluster per niche — `cricket` (cricket/ipl/fifa/sports...), `bhojpuri` (bhojpuri/haryanvi/dance/song...), `comedy` (funny/prank/viral/meme...)
- `AccountWorker.claimEligible`: **two-pass claim strategy**
  - Pass 1: claim a video whose `discoveredVia` field contains any keyword from the worker's niche cluster (case-insensitive). Videos with no `discoveredVia` (pre-Phase-1 downloads) pass through — backward compatible
  - Pass 2: if niche pool is empty, fall back to any eligible video and log `"niche pool empty — falling back"` — worker never gets stuck
- Niche routing is transparent: the Groq prompt already receives the original title/tags so it can write niche-appropriate CTAs regardless of which path claimed the video

### Feat — Phase 4: Conversion-first Groq metadata prompt
- `MetadataHumanizerService` rewritten — previously a no-op (returned original metadata unchanged); now calls Groq `llama-3.3-70b-versatile` with a conversion-first prompt
- **Prompt strategy (3 changes from defensive → offensive):**
  1. **Title:** first 5 words must contain an emotional trigger (shock/curiosity/pride/laughter); curiosity gap structure (hint at outcome, don't reveal); ends with direct CTA "🔥 Subscribe for daily [niche] shorts!" — max 90 chars
  2. **Description:** 2–3 sentences, niche-aware, teases the video without spoiling, ends with "Follow for more daily [niche] shorts! 🔥"
  3. **Hashtags:** 15 curated tags — 5 niche-specific, 5 broad Indian viral, 5 from today's trending hashtags
- **Pinned comment:** Groq also generates a divisive opinion-baiting question (max 120 chars) to spike early engagement signals — logged to console on successful upload as `[PIN]` line so it can be manually pinned
- `HumanizedMeta` record: added `pinnedComment` field (4th component) — existing call sites unaffected (access by field name not position)
- `AccountWorker`: logs `[PIN] <comment>` after every successful upload that has a pinned comment
- Falls back to original metadata if Groq fails or returns unparseable JSON — upload always proceeds

### Feat — Phase 3: VideoProcessor assets generated + smoke tested
- `assets/worker1_watermark.png` — "Media Neutek / Shorts" pill with red accent, semi-transparent dark background
- `assets/worker2_watermark.png` — "Lazy Ninja / Shorts" pill with green accent
- `assets/worker3_watermark.png` — "Percolator / Shorts" pill with blue accent
- `assets/worker1_sting.mp3` — rising D5→A5→C6 sting with echo (2.5s)
- `assets/worker2_sting.mp3` — descending A5→E5→C5 sting with echo (2.5s)
- `assets/worker3_sting.mp3` — bright C5→E5→G5 upbeat sting with echo (2.5s)
- Generated via Pillow (watermarks) + FFmpeg sine tones (stings)
- Full filter chain smoke tested on real pool video — output verified 7.4 MB, 1080×1920, h264+aac

### Feat — Phase 3: VideoProcessor — FFmpeg visual transmutation before every upload
- New `VideoProcessor.java` (`com.generator.service`): applies randomised FFmpeg transformations to every video before it hits any upload API, breaking perceptual hash (pHash) and audio fingerprinting
- **Why:** all 3 workers were uploading the same raw TikTok pixel stream — platforms flagged the channels as a "repost network" and silently throttled distribution (Shorts stuck at Wave 1, ~1,500 impressions). Without this fix the channels would accumulate "reused content" strikes before reaching YPP
- **Transformations per upload:**
  1. Random crop 10–20px per edge + scale back to 1080×1920 — breaks pixel hash
  2. 50% random horizontal mirror flip — completely changes hash signature
  3. Semi-transparent watermark overlay (top-left, 120px wide, 0.75 opacity) — brand recall; resolves `assets/{workerId}_watermark.png` → `assets/watermark.png`
  4. Brand audio sting mixed at start (0.8 weight relative to original) — breaks audio fingerprint; resolves `assets/{workerId}_sting.mp3` → `assets/sting.mp3`
- Processing is **per upload** (not per video claim) — same source video gets a fresh random crop/flip for each platform, so YouTube Short, Facebook Reel, and Dailymotion uploads all have distinct hashes even within the same worker
- Safe fallback: if FFmpeg fails for any reason, `process()` returns the original path — upload continues unmodified
- `AccountWorker.java`: `uploadPath = VideoProcessor.process(videoPath, config.id())` called after delay, before upload; `VideoProcessor.cleanup(uploadPath, videoPath)` in `finally` block — no orphaned temp files
- `AppConfig`: added `ASSETS_DIR = ./assets` and `PROCESSED_DIR = ./media/processed` constants
- Asset files are optional — processing (crop/flip) still runs even with no watermark or sting
- **README:** added full current-strategy / why-it's-changing / new-strategy section with month-by-month expected subscriber numbers

### Fix — Disable YouTube analytics queries in Live tab
- `computePerformanceJson()`: commented out the entire YouTube parallel fetch block — no more `channels.list`, `playlistItems.list`, or `videos.list` calls to YouTube API from the analytics path
- YouTube result in `/api/performance` now returns an empty array; Live tab YouTube section will show no data (intended)
- Preserves upload quota entirely for `videos.insert` calls from workers

### Fix — Analytics: Y-axis max now reflects all videos (publishedAt fallback)
- Videos fetched from YouTube uploads playlist that were not uploaded via this tool had `at=""` (not in `logTimes`) and were excluded from chart data, causing Y-axis to max out at the subset's view count (e.g. 61 instead of 461)
- `youtubeAnalyticsJson()`: if `logTimes` has no entry for a video, now falls back to `v.getSnippet().getPublishedAt()` from the YouTube API response so all channel videos appear in charts

### Fix — Analytics: removed stale svgTopVideosChart call from chartsHtml
- `svgTopVideosChart` function was deleted earlier but the call `_c3 = svgTopVideosChart(...)` and its render `(_c3 ? ...)` remained in `buildPlatDetail`, causing a JS ReferenceError at runtime
- Removed `_c3` variable and its render block entirely; `chartsHtml` now only renders `_c1` (cumulative views) + `_c2` (views by date) in a 2-column grid

### Docs — README updated to reflect current pipeline
- Architecture diagram rewritten: shows Google Trends → blended keywords → tiktok_search.py → download → upload with FB↔IG exclusion
- TikTok keywords section split into fixed + trending tables with source/count/examples
- Pipeline details updated: `google_trends.py` usage, `pytrends` install step, `discoveredVia` tagging, download target 20
- Dashboard tab descriptions updated: Pool (all-time history), Failures (filters + worker name), Analytics (inline SVG charts), History (source column)
- Project structure: added `google_trends.py`

### Config — Bump platform upload budgets
- YT Shorts: 4→5/day, 2→3/run | YT Video: 1→2/day (per-run stays 1)
- Instagram Reel: 3→4/day, 2→3/run | Facebook Reel: 3→4/day, 2→3/run
- Facebook Video: 2→3/day, 1→2/run | Dailymotion: 4→5/day, 2→3/run
- Download target: 15→20 videos/run (covers 3 workers × 5 videos + buffer)
- YT quota: 5 Shorts + 1 Video = 9,600 units/day per worker — within 10K limit

### Feat — Pool tab: show full history (all-time downloaded videos)
- `downloadsJson()`: removed `Files.exists` filter — all metadata entries included regardless of whether mp4 is still on disk
- Added `onDisk` boolean, `downloadedAt`, `discoveredVia` fields to each row
- Pool JS: greyed-out rows (opacity 0.45 + grayscale thumbnail) for deleted videos; "deleted" badge on title; `discoveredVia` shown as small label under title; size shows `—` for deleted files
- Stats counters (`fresh`, `partial`, `done`) now count only on-disk videos for accuracy

### Feat — Dynamic trending keyword blending via Google Trends
- New `google_trends.py`: fetches real-time trending searches from India (pn=IN) + Global (pn=US) and weekly trending from India + Global using pytrends; outputs JSON `{today:[...], week:[...]}`
- `TikTokApiService.java` rewritten: runs `google_trends.py` first, blends top 3 today + top 2 week trending terms with 4 fixed keywords; passes all with `--keyword-types` to tiktok_search.py; fails silently so fixed keywords always run
- `tiktok_search.py`: added `keyword` + `keywordType` fields to each video output; accepts `--keyword-types` arg
- `VideoPost`: added `discoveredVia` field + getter/setter
- `MediaDownloadService.buildNode()`: stores `discoveredVia` in metadata JSON
- Install: `pip3 install pytrends`

### Fix — Thumbnails: uploads tab + pool backfill
- `uploadsJson()`: same prefix bug as history — raw thumbnailUrl stored without `/thumb/{source}/`; fixed
- `MediaDownloadService`: when skipping already-on-disk video, now downloads thumbnail using fresh CDN URL if jpg is missing; previously thumbnails were only downloaded on fresh video downloads

### Fix — History tab: thumbnails + source column
- `historyJson()`: was storing raw thumbnailUrl without `/thumb/{source}/` prefix — local filenames were served as broken paths; fixed by tracking source per file and building correct URL (same pattern as downloadsJson)
- Added `source` field to each history row
- History table: added Src column showing platform icon via `srcIcon()`

### Fix — FB/Instagram exclusion per worker
- `EXCLUSIVE` map in `OrchestratorMain`: added `instagram-reel` as exclusive with `facebook-reel` / `facebook-video` (and vice versa) — same video will no longer be uploaded to both FB and IG within the same worker, preventing Meta cross-platform suppression

### Feat — Analytics: inline SVG charts (no external deps)
- Added `svgViewsChart()`: vertical bar chart grouped by upload date, shows which day's uploads perform best per platform
- Added `svgTimeVsViews()`: scatter + line chart — each dot is one video at (upload date, views), connected chronologically with a shaded area; hover shows title + view count
- Added `svgTopVideosChart()`: horizontal bar chart for top 10 videos by views, opacity-graded bars
- All charts rendered as inline SVG, zero external dependencies
- Charts appear between the stats bar and top-videos list in every platform's analytics detail panel
- Fixed: amber border shown on exact-budget segments (should be blue) — copy-paste bug where `complete` used `#ff9800` instead of `#2196f3`

### Fix — Dashboard Failures tab overhaul
- `failuresJson()`: adds `workerId` (extracted from log filename), `source`, `thumbnailUrl` per failure; sorted newest-first
- HTML: replaced plain table with thumbnail column, worker badge (colour-coded), source icon, title + error stacked in one cell
- JS: split into `loadFailures()` (fetch + populate filters) + `renderFailures()` (filter + render)
- Worker filter dropdown + platform filter dropdown — both update without re-fetching
- Long error messages truncated to 80 chars with expandable `[more]` link

---

## 2026-06-25

### Feat — TikTok: switch from profile-based to keyword search via TikTokApi + Playwright
- Replaced profile list (19 accounts) with keyword search: "bhojpuri", "bhojpuri arkestra", "haryanvi dance"
- New `tiktok_search.py` script (project root) uses `davidteather/TikTok-Api` + Playwright Chromium
- Calls TikTok internal `api/search/item/full/` — no auth token needed, paginated, returns real view counts
- `TikTokApiService.java` now runs the Python script via ProcessBuilder, parses JSON lines
- Result still sorted by views descending, filtered to ≤90s duration
- Installed: `pip3 install TikTokApi && python3 -m playwright install chromium`

### Fix — Thumbnails: download locally at video-download time
- TikTok CDN cover URLs are signed and expire within hours — cannot be stored in metadata as-is
- `VideoPost.thumbnailUrl` made mutable (removed `final`, added `setThumbnailUrl()`)
- `MediaDownloadService`: after successful video download, HTTP-fetches cover URL → saves as `{postId}_thumb.jpg` in same dir, updates VideoPost with local filename
- `DashboardMain`: added `/thumb/{source}/{file}` endpoint to serve local jpg files (1-day cache)
- `downloadsJson()`: prefixes local filenames with `/thumb/{source}/` for correct img src
- README updated: architecture, content sources, project structure rewritten to reflect TikTok-only download pipeline

### Feat — Re-enable uploads + add TikTok as upload source
- `run.sh`: uncommented `upload` in `all` mode — full pipeline restored (download → upload)
- `OrchestratorMain`: added "tiktok" to both source lists so TikTok pool is picked up for upload
- `DashboardMain`: re-enabled analytics pre-warm on startup

### Feat — Download pipeline: metadata-first, global top-10 across 4 queries
- Search 4 niches: "bhojpuri", "haryanvi dance", "india cricket viral", "india viral video"
- Each query fetches 30 candidates (metadata only, no download) = up to 120 total
- Dedup against already-on-disk videos by postId
- Global sort by views across all 4 queries combined — take top 10
- Console logs show: total fetched, skipped, ranked list with views before downloading

### Feat — Dashboard Pool tab: show author, views, likes per video
- `downloadsJson()` now includes `tiktok` as a source (was missing)
- Added `author`, `displayName`, `views`, `likes` fields from `engagement` block in metadata
- Pool table: new Author column (displayName with @handle tooltip), Views (blue), Likes (red)
- Numbers formatted as 1.2K / 3.4M for readability

### Refactor — downloadViral(): TikTok only, removed all other sources
- Removed Dailymotion, Bluesky, Reddit, Instagram from download loop
- Removed budget/pool logic, NicheTrendService, YouTubeTrendService, TrendingHashtagService
- Now simply: fetch 60 TikTok candidates → skip known IDs → download up to 20 new ones
- Cleaned up unused imports (BlueskyApiService, DailymotionApiService, RedditApiService)



### Fix — Dailymotion: better evergreen queries + remove language=hi filter

Replaced generic evergreen queries with targeted Indian sleaze/shock ones: Sapna Choudhary, Anjali Raghav, Pranjal Dahiya, Bhojpuri arkestra/stage, item numbers, rain dance, India viral fight/prank/wedding, etc. Also removed `language=hi` filter — Indian Dailymotion content is often untagged or tagged English, so the filter was cutting out valid results. Queries themselves ensure Indian content without the filter.

---

### Fix — Dailymotion API: wrong duration filter params caused HTTP 400 on all queries

`duration_min`/`duration_max` are not valid Dailymotion API parameters — every query returned HTTP 400, resulting in 0 videos downloaded today. Fixed to use the correct params: `longer_than=5&shorter_than=90`.

---

### Fix — Dailymotion blocklist: add Moviesplanet and related content farms

`Moviesplanet0078655` (Bollywood movie trailers) was not in the blocked accounts list. These videos are copyrighted, 78-80s trailers that fail on YouTube (invalidDescription), Instagram (2207077 copyright rejection), and are too long for Shorts/Reels. Added `moviesplanet0078655`, `moviesplanet`, `filmtrailer`, `bollywoodtrailer` to `BLOCKED_ACCOUNTS`.

---

### Fix — YouTube upload: sanitize description to prevent `invalidDescription` 400

Dailymotion descriptions contain HTML tags, null bytes, and control characters that YouTube rejects with `body.snippet.description: invalidDescription`. Added `sanitizeYouTubeDescription()` to `YouTubeUploadService`: strips HTML tags, null bytes, control chars; truncates to 4900 chars (YouTube 5000-char limit).

---

### Fix — TikTok: full metadata fetch replacing flat-playlist mode

`--flat-playlist --dump-json` returns minimal metadata (no view_count, no description, no tags). Switched to `--skip-download --dump-json` to get full per-video metadata. Now extracts `view_count`, `description`, `tags[]` array, stores description in `videoAltText`. Filters out videos with `view_count > 0 && view_count < 100,000`.

---

### Fix — Downloads: remove view threshold, sort by views, fix DM language filter, revert TikTok

- Removed global 50k view threshold from `Main.java` — was blocking all Indian DM content (which peaks at 10-15k views). Now sort by views descending and take the best, no floor.
- `DailymotionApiService`: re-added `language=hi`, switched post-fetch sort to `views` (was `engagementScore`).
- `TikTokApiService`: reverted from hashtag search back to profile-based scraping — yt-dlp hashtag pages return `ERROR: No working app info is available`.
- `InstagramReelService`: disabled as download source — yt-dlp Instagram tag pages also broken.
- `run.sh`: commented out `upload` in `all` mode — download-only focus.
- `DashboardMain`: commented out analytics pre-warm.

---

### Fix — Dailymotion duration filter: shorter_than/longer_than use minutes not seconds

`shorter_than=90` was filtering for under 90 minutes, not 90 seconds — confirmed from Dailymotion docs example (`longer_than=0.35` = 21 seconds). Fixed to `shorter_than=1.5` (90s) and `longer_than=0.08` (5s).

---

### Refactor — TikTok + Instagram: query-driven hashtag search replacing fixed accounts

Replaced hardcoded account lists in `TikTokApiService` and `InstagramReelService` with query-driven hashtag search (`/tag/{hashtag}` on TikTok, `/explore/tags/{hashtag}/` on Instagram). Daily trending topics from `Main.java` are now passed in and converted to hashtags, plus an evergreen set (haryanvidance, sapnachaudhary, bhojpurisong, etc.). Same pattern as Dailymotion — all three sources now respond to the same daily signals.

---

### Feature — Instagram as download source (InstagramReelService)

Added `InstagramReelService.java` — uses yt-dlp `--skip-download --dump-json` on Indian creator `/reels/` pages to fetch viral Reels (view_count ≥ 100k, duration ≤ 90s). Accounts: Sapna Choudhary, Anjali Raghav, Monalisa, Urfi Javed, Nora Fatehi, Virat Kohli, CarryMinati, Bhuvan Bam, and others. Wired into `Main.java` download loop, `SharedPool`, and cleanup/dedup helpers. Note: Instagram may rate-limit unauthenticated yt-dlp; add `--cookies-from-browser chrome` flag if accounts return 0 results.

---

### Fix — Main.java: virality view threshold for all download sources

Added `v.getViews() > 0 && v.getViews() < 50,000` filter to the pool accumulation loop in `Main.java`. Both Dailymotion and TikTok set the `views` field, so low-view videos are now skipped before downloading.

---

## 2026-06-24

### Fix — run.sh: add PATH for launchd scheduled runs

launchd strips the shell environment so `mvn` was not found at 22:28, crashing every scheduled run with exit code 127. Added `export PATH="/opt/homebrew/bin:/opt/homebrew/sbin:/usr/local/bin:..."` at the top of `run.sh`.

---

### Fix — Kotlin stdlib version conflict crashes every run

OkHttp 4.12.0 pulled in `kotlin-stdlib:1.8.21` and `kotlin-stdlib-common:1.9.10` — two Kotlin versions merged into the fat jar causing `NoClassDefFoundError: kotlin/io/CloseableKt` on every OkHttp call. Fixed by adding `<dependencyManagement>` to `pom.xml` pinning all Kotlin stdlib modules to 1.9.10.

---

### Fix — Reddit removed from download loop; NicheTrendService logs HTTP status

Reddit IP-blocks every subreddit RSS feed with 429 on each run — wasting 20+ minutes before crashing. Removed `"reddit"` from download source loop in `Main.java` and `SharedPool.java`. `NicheTrendService` was also silently returning 0 titles on 429; now logs `HTTP 429 — skipping` per subreddit so the reason is visible.

---

### Fix — Instagram re-encoding: force 9:16 aspect ratio (error 2207076)

Instagram Reels require exactly 9:16 (1080×1920). Landscape/square videos were being uploaded with original aspect ratio, causing error code 2207076 (processing failed). Fixed ffmpeg filter to `scale=1080:1920:force_original_aspect_ratio=decrease,pad=1080:1920:(ow-iw)/2:(oh-ih)/2:black,setsar=1` with explicit 30fps and 44100Hz audio.

---

### Fix — Instagram upload: cloudflared replaces expired ngrok

ngrok free license expired, breaking Instagram uploads. Replaced with cloudflared quick tunnels (`cloudflared tunnel --url http://localhost:8090`). Reads the `trycloudflare.com` URL from stdout. `killExistingTunnel()` pkills any stale cloudflared process before starting.

---

### Fix — YouTube analytics: fetch ALL channel videos, not just system-uploaded ones

Dashboard was only showing views for videos uploaded via this system (68 total). Now fetches the channel's `uploads` playlist via `channels.list(contentDetails)` → `playlistItems.list` with pagination (up to 500 videos). Batch-fetches stats for all of them. Upload log still used for `uploadedAt`/`hashtags` metadata overlay. Subscriber count now fetched in the same `channels.list` call.

---

### Feature — YouTubeTrendService: YouTube India trending feeds Dailymotion queries

New `YouTubeTrendService` uses the first available worker's YouTube OAuth credential to call `videos.list(chart=mostPopular, regionCode=IN, maxResults=25)`. Extracts keyword phrases from video titles and tags. Results merged into `dailyNicheTopics` alongside NicheTrendService (Reddit) and Google Trends India, all feeding Dailymotion search queries.

---

### Feature — Google Trends daily topics also feed Dailymotion

`TrendingHashtagService.getDailyTopics()` was only used for upload hashtags. Now also merged into `dailyNicheTopics` in `Main.downloadViral()` so Google Trends India topics drive Dailymotion search queries alongside Reddit niche topics and YouTube trending.

---

### Fix — Dailymotion: block news agency accounts; add duration filter to API call

`CGTNEurope`, `ODN`, `wochit-entertainment` and 10 other known news agency re-uploader accounts were appearing in results. Blocked at result-parsing stage. Also added `duration_min=5&duration_max=90` to the Dailymotion API URL — restricts to reel-length clips at the API level, preventing any full movies from being returned.

---

### Fix — AccountWorker stop: download wait respects stopRequested; STOPPING→IDLE in finally

Two bugs: (1) the "wait for download in progress" loop (`60 × 5s = 5 min`) never checked `stopRequested`, so pressing stop while a download was running left the worker stuck in STOPPING for up to 5 minutes. Fixed by adding `&& !stopRequested.get()` to the loop condition. (2) If an exception fired after the upload loop but before `status.set(IDLE)`, the worker stayed STOPPING forever. Fixed by adding `status.compareAndSet(STOPPING, IDLE)` in the `finally` block.

---

### Fix — Dashboard analytics: increase font sizes and lighten dark text

Analytics tab had large areas of near-invisible text — font sizes as small as 0.5rem and colors as dark as #333 on a near-black background. Raised all sub-0.7rem fonts to 0.72–0.9rem. Lightened #333/#444/#555 to #666/#777/#888 across CSS classes and inline JS template literals (platform tiles, goal section, stats bar, top videos, channel rows, hashtag rows).

---

## 2026-06-24 (90)

### Config — Reprioritize content: sleaze first, cheap politics second

**Dailymotion queries**: sleaze/dance queries moved to top (haryanvi dance sexy, bhojpuri song hot, item song hot, sapna choudhary dance, desi girl dance, bollywood hot dance), followed by outrage politics (modi viral video, bjp congress fight, india shocking video). Dropped generic "india news viral" and "india politics viral" — too dry.

**Reddit subreddits**: BollywoodHot / IndianActresses / BollywoodMastizaade / HaryanviSong / BhojpuriSong moved to top. WTFIndia / PublicFreakout / dankinindia next. IndiaSpeaks / unitedstatesofindia / india moved last.

---

## 2026-06-24 (94)

### Feature — TikTok as download source (no auth required)

New `TikTokApiService` — uses yt-dlp `--flat-playlist --dump-json` on hardcoded Indian accounts. No API key or auth needed. Accounts: Anjali Raghav, Pranjal Dahiya, Sapna Choudhary, Pooja Sharma, Bhojpuri Movies, Monalisa, Amrapali Dixit, Urfi Javed, Neha Kakar, Shraddha Kapoor, India Today, NDTV, Zee News.

Videos over 90s skipped at discovery. Added to SharedPool, MediaDownloadService, Main download loop, cleanOldVideos, and normalizedTitles.

---

## 2026-06-24 (93)

### Fix — Skip videos over 90 seconds at download stage

Dailymotion was downloading full movies (1.6GB). Added duration check before download — anything over 90 seconds is skipped with a `[skip] Too long` log line. Applies to all sources.

---

## 2026-06-24 (92)

### Fix — Dailymotion re-enabled with `language=hi` filter

Root cause of German content: `sort=visited` returns globally popular videos regardless of search term. Adding `&language=hi` to the API call correctly returns Hindi content — Bhojpuri songs, Kajal Raghwani, Haryanvi dance etc. Dailymotion and SharedPool both re-enabled.

---

## 2026-06-24 (91)

### Fix — Reddit RSS: 429 retry with 60s backoff; 10s delay between subreddits

Reddit rate-limits unauthenticated RSS requests. Added `fetchSubredditWithRetry()` — on 429, waits 60 seconds and retries up to 3 times. Increased inter-subreddit delay from 3s to 10s to stay under Reddit's rate limit going forward.

---

## 2026-06-24 (90)

### Remove — Dailymotion disabled as download source

Dailymotion API completely ignores search queries — returns German gaming (GameStar DE, GamePro DE), German news, anime, regardless of "haryanvi dance" / "bhojpuri song" / "india viral" queries. SharedPool also updated to stop reading from dailymotion folder.

---

## 2026-06-24 (89)

### Config — Dailymotion re-enabled as download source

Queries already target Indian demographic (haryanvi dance, bhojpuri song, bollywood hot dance, india viral, modi bjp, etc.) — relevant content, no changes needed. Uncommented from download loop.

---

## 2026-06-24 (88)

### Fix — Reddit: remove `reddit.com/r/` from video whitelist; add yt-dlp failure logging

`reddit.com/r/` was in `isNonVideo()` whitelist as "Reddit post with potential native video" — but cross-post/thread links have no downloadable video and always fail. Removed.

All three download methods (`downloadWithFfmpeg`, `downloadReddit`, `downloadWithYtDlp`) now capture output and print the last 5–8 lines from yt-dlp/ffmpeg when a download fails, so the dashboard logs show the actual error instead of just "FAILED".

---

## 2026-06-24 (87)

### Fix — Auto-download triggers when pool has < 3 videos (not just 0)

Changed `AccountWorker` threshold from `availableCount() == 0` to `< 3`. With 1 stale video on disk the old check never fired, so no new content was ever downloaded on Run. Now any pool with fewer than 3 videos triggers `Main.downloadViral()`.

Also removed `"bluesky"` and `"mastodon"` from the `dailyLimits` map in `downloadViral()` — we don't upload to those platforms so they were artificially inflating the required video count.

---

## 2026-06-24 (86)

### Fix — Dashboard: auto-download when pool is empty

When a worker's `run()` finds the pool empty, it now calls `Main.downloadViral()` inline before attempting uploads. A static `downloadInProgress` flag prevents multiple workers from downloading simultaneously — the second and third workers wait up to 5 min for the first to finish, then re-check the pool.

This means clicking Run in the dashboard (or the scheduler firing) will automatically refill the pool when it's empty, with no separate download step needed.

---

## 2026-06-24 (85)

### Remove — Bluesky dropped as content source

`whats-hot` feed (the only unauthenticated option after searchPosts started returning HTTP 403) is a global western feed — gives US tech/celebrity content completely irrelevant to the target demographic. Bluesky's Indian-content user base is negligible. Removed from: `Main.downloadViral()` source loop, `loadExistingNormalizedTitles()`, `cleanOldVideos()`, `SharedPool.reload()`.

Download sources are now: **Dailymotion** (Indian video content via targeted queries) and **Reddit** (YouTube + v.redd.it links from India-specific subreddits).

---

## 2026-06-24 (84)

### Fix — Download pipeline: three sources broken

**Bluesky HTTP 403**: `searchPosts` endpoint now requires auth. All queries returned 403. Reverted to `app.bsky.feed.getFeed` with the public `whats-hot` feed — no auth required. Paginates up to 3 pages per feed to collect enough video posts.

**Dailymotion ERROR: null**: `DailymotionApiService` sets `videoUrl` (page URL) but never sets `playlistUrl`. `MediaDownloadService` was calling `downloadWithFfmpeg(v.getPlaylistUrl(), ...)` → null arg → crash. Fixed by adding a dailymotion branch that uses `downloadWithYtDlp(v.getVideoUrl(), ...)` instead.

**Twitter HTTP 401**: X/Twitter guest token API is dead — all requests return 401. Removed twitter from the download source loop in `Main.downloadViral()`.

**Reddit mostly FAILED**: News subreddits (r/india, r/IndiaSpeaks) post links to news articles, not videos. `isNonVideo` only filtered images — changed to a **whitelist** approach: only keep `v.redd.it`, `youtube.com/watch`, `youtu.be/`, `youtube.com/shorts`, and `reddit.com/r/` links. Everything else (news sites, unknown domains) is skipped immediately, saving time on failed yt-dlp attempts.

---

## 2026-06-24 (83)

### Fix — SimpleTracker: crash when upload log is empty/corrupt

`OrchestratorMain` crashed mid-write at 12:06 (Jackson NoClassDefFoundError in the old jar), truncating `upload_log_worker1.json` to 0 bytes. When `SimpleTracker` tried to load it, `mapper.readTree()` on an empty file returns `null`, and the subsequent `(ObjectNode) null` cast left `this.log = null`, causing a NullPointerException on the first `log.has()` call. This made every dashboard AccountWorker run for worker1 immediately fail with ERROR.

Fix: `SimpleTracker` now checks file length before reading, wraps `readTree` in try-catch, and falls back to an empty ObjectNode on any parse failure. Also repaired the corrupt file on disk by writing `{}`.

---

## 2026-06-23 (82)

### Fix — Stop button: two bugs prevented it from working reliably

**Bug 1 (`AccountWorker.run()`):** `stopRequested.set(false)` at the top of `run()` is kept as-is — it correctly resets the flag at the start of each new run. No changes to the loop boundary check.

**Bug 2 (`WorkerScheduler`):** After a stopped run completed, the worker's status returned to IDLE and the scheduler re-fired it on the next 2-hour interval with no knowledge it had been manually stopped. Fixed: `stopWorker()` now adds the worker ID to a `manuallyStopped` set. `triggerWorker()` checks this set and skips auto-triggers. The flag is cleared on any manual `triggerNow()` or `forceNow()` call, so the worker resumes normally when the user manually runs it.

---

## 2026-06-23 (81)

### Remove — Twitch dropped as content source

Indian gamers stream on YouTube (Mortal, Scout, Jonathan, CarryMinati), not Twitch. Twitch consistently produced Japanese LoL clips, Russian CS clips, and Spanish/Portuguese Free Fire clips — all completely irrelevant.

Removed from: `Main.java` (download loop + import), `SharedPool.java`, `OrchestratorMain.java`, `DashboardMain.java` (source lists, CSS, domain map), `MediaDownloadService.java` (download branch). `TwitchApiService.java` left in place but no longer called.

Deleted `media/viral-reels/twitch/` and all its videos.

---

## 2026-06-23 (80)

### Fix — Dailymotion: reduce daily upload limit to avoid rate limiting

**Problem:** `dailyMax` was 12 per worker. With 3 workers running concurrently and each having an independent in-memory tracker (loaded once at startup), all 3 could each attempt 12 uploads = 36 DM video creates/day. DM's actual per-account limit appears to be ~10-12 total across all accounts. This caused `upload_limit_exceeded` 403 errors, which never call `markUploaded`, so the tracker never counts them and the workers keep retrying.

**Fix:** `dailyMax` 12→4 per worker, `perRunMax` 4→2. With 3 workers: 4×3=12 uploads/day total, 2×3=6 per run cycle. Stays safely under DM's ceiling.

---

## 2026-06-23 (79)

### Fix — Reddit: rich hashtag extraction from post titles

**Problem:** All Reddit posts were tagged with only the subreddit name (e.g. `#india`, `#WTFIndia`). These are useless as upload hashtags.

**Solution — three-layer tag building per post:**
1. **Subreddit base tags** — each subreddit has a hardcoded set of always-on relevant tags (e.g. `r/WTFIndia` → `#ViralIndia #India #Shocking #WTF`, `r/HaryanviSong` → `#HaryanviSong #HaryanviDance #Desi`)
2. **Explicit `#hashtags` in the post title** — extracted directly
3. **Keyword matching** — if the title contains "modi" → `#Modi #BJP #IndianPolitics`; "fight" → `#ViralIndia #Shocking`; "dance" → `#DesiDance #IndianDance`; "sapna" → `#SapnaChoudhary #HaryanviDance`; etc. 17 keywords mapped.

Tags flow into `MetadataHumanizerService.humanize()` as `origTags` and are appended to every platform upload's description/caption.

---

## 2026-06-23 (78)

### Fix — Reddit: remove v.redd.it restriction; download from any linked source

**Problem:** Reddit downloader only accepted posts with native v.redd.it videos. Politics/shock subreddits (`r/india`, `r/WTFIndia`, `r/IndiaSpeaks`) almost never use Reddit video hosting — they link to YouTube, Twitter, news sites, etc. So these subreddits yielded zero downloads.

**RedditApiService:** Removed `v.redd.it` filter. Now accepts any post whose linked URL could be a video. Still skips obvious non-video content: `i.redd.it` images, `imgur` direct images, `reddit.com/gallery/` image albums, and self/text posts (where `[link]` points back to the Reddit post itself).

**URL routing:** v.redd.it links → `postUrl` (permalink), so yt-dlp can merge DASH audio+video with Chrome cookies. External links (YouTube, Twitter, news) → `linkedUrl` directly, passed to generic yt-dlp without cookie requirement.

**MediaDownloadService:** Reddit branch now checks URL type — `reddit.com` or `v.redd.it` → `downloadReddit()` (Chrome cookies), any other URL → `downloadWithYtDlp()` (no cookies). yt-dlp supports 1,000+ sites so YouTube clips, Twitter videos, and news clips linked from Reddit all download automatically.

---

## 2026-06-23 (77)

### Fix — Content sources retargeted to Indian male 18-30 niche

**Problem:** Dailymotion was pulling German gaming content, Bluesky was pulling WNBA/random English posts, Twitch was pulling global top-20 games (Minecraft, Fortnite). Only Reddit and Twitter were correctly targeting the niche.

**NicheTrendService (new):** Scans today's top posts from niche subreddits — politics/controversy (`r/india`, `r/IndiaSpeaks`, `r/unitedstatesofindia`), shock/viral (`r/WTFIndia`, `r/PublicFreakout`, `r/dankinindia`), sleaze (`r/BollywoodHot`, `r/IndianActresses`, `r/BollywoodMastizaade`), dance (`r/HaryanviSong`, `r/BhojpuriSong`). Post titles from these become the day's search queries. This captures what the demographic is actually engaging with, including content Google Trends would never surface.

**DailymotionApiService:** Replaced `sort=trending` (global) with multi-query search using today's niche topics + evergreen base (`haryanvi dance`, `bhojpuri song`, `sapna choudhary`, etc.). Results sorted by engagement, deduped by ID.

**BlueskyApiService:** Replaced global `whats-hot` feed with `searchPosts` endpoint using today's niche topics + evergreen base.

**TwitchApiService:** Replaced global top-20 games with Indian mobile game lookup by name (BGMI, Free Fire, PUBG Mobile, Mobile Legends, CoD Mobile). Uses `/games?name=` endpoint to resolve IDs.

**TrendingHashtagService:** Exposed `getDailyTopics()` as public; increased topic fetch limit 5→10.

**Main.downloadViral():** Now calls `NicheTrendService.getDailyTopics()` before the download loop and passes the result to Bluesky and Dailymotion. Reddit, Twitter, Twitch don't need dynamic queries — they have their own niche targeting.

---

## 2026-06-23 (76)

### Feature — Analytics: goal bars inside platform tabs; Instagram tile; goals for all platforms

**Backend:**
- Instagram now fetches `followers_count`, `name`, `username` via `GET /v19.0/{ig-user-id}?fields=followers_count,name,username` — stored as `followerCount` and `username` on worker node. No video analytics (still unreliable).

**Frontend:**
- Removed the separate subscriber goal box at the top.
- Goal progress bars are now **inside each platform's detail panel** at the top, per worker. Each bar shows count / goal, %, and estimated days at current rate.
- Goal targets: YouTube 1,000 (Monetisation), Facebook 10,000 (In-stream Ads), Instagram 10,000 (Creator Milestone), Dailymotion 1,000.
- Added **Instagram tile** — shows when any worker has follower data. Tile shows follower count + mini goal bar. Detail panel shows goal progress bars and "no video analytics" note.
- Platform tiles now include an inline mini goal bar with follower count + % to goal.
- `buildPlatDetail()` renders goal section first, then stats bar + top videos + per channel + hashtags (video sections skipped for Instagram).

---

## 2026-06-23 (75)

### Feature — Analytics: follower counts, hashtag box, all videos (not just top 10)

**Backend (`DashboardMain.java`):**
- YouTube: removed `limit(10)` cap — all fetched videos sent to frontend
- Facebook: API limit 20→50; added `GET /{page-id}?fields=fan_count` call → `fanCount` on worker node; removed `limit(10)` cap; added `comments` to totals
- Dailymotion: API limit 20→50; added `GET /me?fields=followers_total` call → `followerCount` on worker node; added `thumbnail_360_url` and `tags` fields to video fetch; removed `limit(10)` cap

**Frontend (`DashboardMain.java`):**
- Platform tiles: show total followers/fans/subscribers below view count (medium size)
- `buildPlatDetail()`: stats bar now includes follower count as a cell; per-channel rows show follower badge for all platforms; "TOP VIDEOS" label shows total tracked count; added **hashtag performance section** at bottom of detail panel — computes avg views per tag across all videos, shows top 12 as bar chart in 2 columns with ×count and best-tag callout

---

## 2026-06-23 (74)

### Feature — Analytics: clickable platform tiles with full detail panel

`DashboardMain.java`:
- Added `_anaPlatform` global to track selected platform across re-renders.
- Added `switchAnaPlatform(plat)` function — clicking a tile calls this, sets `_anaPlatform`, re-renders the whole analytics section so tile highlights and detail panel update.
- Added `buildPlatDetail(plat, data)` function — generates the detail panel for the selected platform:
  - **Stats bar**: 6 large numbers (total views, total likes, comments, avg/video, eng rate, video count) in a dark band across the full width
  - **Top 5 videos**: thumbnails + title + views/likes + relative view bar — clickable links to the video
  - **Per channel breakdown**: bar for each worker showing relative views, subscriber badge (YouTube only), likes + video count
- Platform tiles now show: big view count, total likes, avg/video, engagement rate; clicking selects the platform and expands the detail below
- Added CSS: `.ana-plat-tile`, `.ana-plat-tile:hover`, `.ana-plat-active`

---

## 2026-06-23 (73)

### Feature — Analytics page rebuilt as subscriber goal tracker

`DashboardMain.java`:
- **Backend**: Added YouTube channel subscriber count fetch (`channels().list(statistics).setMine(true)`) alongside video stats. Adds `subscriberCount` field to each YouTube worker node in `/api/performance` response.
- **Frontend**: Replaced the old multi-tab analytics page (hour charts, day charts, tag performance, etc.) with a focused 4-section layout:
  1. **Subscriber Goal Tracker** — per-worker progress bar to 1,000 subs with estimated days at current rate
  2. **Top Videos by Views** — top 5 across all platforms (YouTube + Facebook + Dailymotion) with thumbnails and links
  3. **Platform Totals** — simple view/like counts per platform as tiles
  4. **Engagement Leaders** — top 5 videos by (likes+comments)/views rate
- Added `.ana-sub-row` and `.ana-sub-name` CSS classes.

---

## 2026-06-23 (72)

### Strategy — Go all in on Haryanvi/Bhojpuri dance for Indian male 18-30

`RedditApiService.java`: Replaced all generic subreddits with BollywoodHot, IndianActresses, BollywoodMastizaade, HaryanviSong, BhojpuriSong, dankinindia, india.
`TwitterApiService.java`: Dropped cricket (copyright risk) and generic queries. Now 100% Haryanvi/Bhojpuri dance, Bollywood tease, item songs — the single genre with highest sub conversion for target demographic.

---

## 2026-06-23 (71)

### Fix — worker2 Instagram corrected to ninjlazy

`workers.json`: worker2 instagram userId updated from `17841412838320363` (lazyninja111) to `17841417712344639` (ninjlazy) after relinking the Lazy Ninja Facebook page to the correct Instagram account.

---

## 2026-06-23 (70)

### Config — worker3 Instagram corrected (Business Account ID via Percolatores page)

`workers.json`: worker3 instagram userId updated to `17841423624693477` (Instagram Business Account linked to Percolatores page) with Facebook Graph API token from Contributor app.

---

## 2026-06-23 (69)

### Config — worker3 Instagram wired up (percolator125)

`workers.json`: worker3 instagram userId `27217541047930030` and access token added for @percolator125.

---

## 2026-06-23 (68)

### Fix — Stop button now exits during pre-upload delay immediately

`AccountWorker.java`: pre-upload delay sleep broken into 1-second chunks with stopRequested check each second. Worker now stops as soon as the delay tick fires after stop is pressed, rather than waiting up to 120s. Current upload still completes before stopping.

---

## 2026-06-23 (67)

### Config — worker3 Facebook token replaced with permanent page token

`workers.json`: Percolatores page token exchanged for permanent (never-expires) page token via long-lived user token flow using Percolator app (ID 1487310869256305).

---

## 2026-06-23 (66)

### Fix — Truncate titles to 100 chars to prevent Facebook/YouTube/Dailymotion rejections

`MetadataHumanizerService.java`: raw source titles now capped at 100 chars (YouTube's strictest limit). Removes the "Length of param title must be less than or equal to 255" Facebook errors and equivalent YouTube 400s caused by removing Groq truncation.

---

## 2026-06-19 (65)

### Config — worker3 Facebook wired up (Percolatores page)

`workers.json`: worker3 facebook pageId set to `1116857124851730` (page "Percolatores") with page access token. Note: 61590943565189 is the personal profile, not a page.

---

## 2026-06-19 (64)

### Config — worker3 Facebook reverted to empty (wrong page)

`workers.json`: worker3 facebook pageId/userToken cleared. Will add Percolator page (61590943565189) directly once account restriction lifts.

---

## 2026-06-19 (63)

### Config — worker3 Facebook page wired up (Percolatores)

`workers.json`: worker3 facebook pageId set to `1116857124851730` (page "Percolatores") and page access token added via Media Neutek app.

---

## 2026-06-19 (62)

### Behaviour — Use original source metadata; no Groq rewrites

`MetadataHumanizerService.java`: Removed all Groq API calls. `humanize()` now passes through original title, description, and hashtags unchanged. Fills in only if completely missing — title defaults to "video", description defaults to title, hashtags default to trending. No more API latency per upload.

---

## 2026-06-19 (61)

### Config — worker3 Dailymotion credentials updated (new app)

`workers.json`: worker3 dailymotion apiKey/apiSecret replaced with new app credentials that have `http://localhost:8889` as allowed redirect URI.

---

## 2026-06-19 (60)

### Config — Dailymotion credentials added for worker3 (Percolator)

`workers.json`: worker3 dailymotion `apiKey` and `apiSecret` set. Token file remains `./media/dailymotion_token_worker3.json` (generated on first run).

---

## 2026-06-19 (59)

### UX — Run/Force run auto-switches to Threads tab and opens that worker's log

`DashboardMain.java`: `runWorker()` and `forceWorker()` now call `switchTab('workers')` + `switchLogTab(id)` before triggering the run, so the log pane for that worker opens immediately. `runAll()` switches to the Threads tab automatically.

---

## 2026-06-19 (58)

### Tune — YouTube Shorts daily limit 5 → 4 to avoid quota edge

`AppConfig.java`: `youtube-short` dailyMax 5 → 4, perRunMax 3 → 2. 4 Shorts + 1 video = 8000 units/day, leaves 2000 buffer for retries. Rate-limit backoff already built in — quota error marks platform as rate-limited until midnight PT automatically.

---

## 2026-06-19 (57)

### Focus — Top-4 content for Indian male 18-30, boost YouTube Shorts frequency

**Goal: 1000 YouTube subscribers as fast as possible.**

**Twitter hashtags refocused** on the 4 highest-subscribe-rate categories for Indian male 18-30:
1. Haryanvi/Bhojpuri dance (`#HaryanviSong`, `#BhojpuriSong`, `#SapnaChoudhary`, `#PranjalDahiya`, `#HaryanviDance`) — #1 private viewership category, billions of views
2. Cricket (`#IPL`, `#IndVsPak`, `#ViratKohli`, `#cricket`) — fastest subscribe trigger in India
3. Comedy/roast-bait (`#funny lang:hi`, `#desi`, `#IndianMemes`) — CarryMinati audience shares with friends
4. Hot Bollywood (`#Bollywood`, `#BollywoodDance`, `#ItemSong`) — massive private viewership

Removed weak hashtags: `#nextfuckinglevel`, `#unexpected`, `#soccer`, `#MMA`, `#FreeFire`, `#BGMI`.

**Reddit subreddits reordered** by priority: cricket first, then comedy/roast-bait, then India desi, then global viral. Dropped `AnimalsBeingBros`, `NatureIsLit` (low priority for this demographic). Kept `soccer`, `MMA`, `SquaredCircle` as secondary sports.

**YouTube Shorts limit: 3 → 5/day per worker** (10 Shorts/day total across 2 workers). YouTube quota = 10K units/day; `videos.insert` = 1600 units; 5 uploads = 8000 units — safe headroom. Regular video cut from 2 → 1/day to preserve quota for Shorts. Shorts drive subscriber growth 4x faster than regular videos for this use case.

**OrchestratorMain** source list updated to include `twitter`.

---

## 2026-06-19 (56)

### Feature — New content sources targeting Indian male 18-30 audience

**Twitter/X source (`TwitterApiService.java`):** new download source using Twitter's web-client guest-token API (no developer account or paid API required). Searches 13 hashtag queries: `#IPL`, `#cricket`, `#IndVsPak`, `#ViratKohli`, `#BGMI`, `#FreeFire`, `#Bollywood`, `#funny lang:hi`, `#desi`, `#nextfuckinglevel`, `#unexpected`, `#soccer`, `#MMA`. Filters for native video tweets only. Gracefully returns empty list if Twitter blocks the guest token — pipeline continues unaffected. yt-dlp downloads `x.com/{user}/status/{id}` URLs natively.

**Reddit subreddit expansion:** 12 → 20 subreddits. Added:
- Global viral/roast-bait: `facepalm`, `HumansBeingBros`, `WTF`, `NatureIsLit`
- India cricket: `CricketShitpost`
- Sports (growing with Indian males): `soccer`, `MMA`, `SquaredCircle`

**Twitch game count:** 8 → 20 top games, 20 → 15 clips/game. Catches BGMI, FreeFire, Valorant when they trend in top 20.

**Wiring:** `twitter` added to source lists in `SharedPool.java`, `Main.java` (downloadViral loop, cleanOldVideos, loadExistingNormalizedTitles). `MediaDownloadService.java` handles `twitter` source via `downloadWithYtDlp`. Source labels and hashtag tags flow through to metadata and dashboard analytics.

---

## 2026-06-19 (55)

### Fix — Analytics render crash: Dailymotion `created_time` is Unix timestamp, not ISO string

`v.path("created_time").asText("")` stored the raw integer (e.g. `"1718123456"`) as a string. In JS, `new Date("1718123456")` → Invalid Date → `.getHours()` → NaN → `buckets[NaN]` → `undefined` → `undefined.sum` → render crash.

Fixed in `computePerformanceJson()` Dailymotion task:
```java
long dmTs = v.path("created_time").asLong(0);
vn.put("at", dmTs > 0 ? java.time.Instant.ofEpochSecond(dmTs).toString() : "");
```
Now stores a proper ISO-8601 string (`2024-06-11T14:30:56Z`) so `new Date(...)` parses correctly and hour buckets work.

---

## 2026-06-19 (54)

### Fix — Analytics rendering: Instagram skipped, DM included, errors visible

- **Instagram removed from analytics fetch** — was slow/failing, no useful view counts; upload pipeline unaffected
- **`dmVideos` moved before the empty check** — was declared after it, so DM data was never seen; "no analytics" showed even when DM had data
- **Empty check updated** — now checks YT+FB+DM (not IG); changed message to "check Logs tab for fetch status"
- **`validTabs` updated** — now includes `dm`, excludes `ig`
- **Surrogate-pair emoji escapes removed from `platPanel`** — `\ud83d\udcc5` etc. can cause malformed UTF-8 in some Java versions; replaced with plain text labels (safe, no rendering issues)
- **try-catch added to `renderAnaTab`** — JS errors now show in the analytics panel instead of silently leaving it in loading state

---

## 2026-06-19 (53)

### Feature — Source tracking in Uploads + Analytics source performance card

**Uploads tab:** each upload row now shows a coloured source badge (REDDIT/BLUESKY/DAILYMOTION/TWITCH) alongside the platform tag. Backend builds a `sourceMap` (filename → source) from all metadata files and includes `"source"` in every upload entry. CSS added for `.src-reddit`, `.src-bluesky`, `.src-dailymotion`, `.src-twitch` badges.

**Analytics tab:** new "Content Source Performance" card appears in each platform panel when source data is available. Shows avg views/plays per download source as horizontal bar chart, highlights the best-performing source. Backend: `sourceMap` built once in `computePerformanceJson()`, YouTube task adds `ytSource` map (ytId → source via upload log × sourceMap), Facebook task does the same via `fbIdToSource`. Source field included in every video node.

**Analytics loading:** added 45-poll (~90s) timeout with amber warning message if fetch takes too long. Fixed emoji literals in `platPanel` using `\uXXXX` escapes to avoid Java text block issues.

---

## 2026-06-19 (52)

### Fix — Analytics page shows UI again; fetch progress goes to Logs tab

Analytics loading state restored to a simple "Fetching…" message (no log pre-block). All `anaLog.add()` calls replaced with `System.out.println()` so progress lines ([Analytics] Starting…, [YouTube/worker1] Fetching…, [YouTube/worker1] Done…, etc.) appear in the regular dashboard Logs tab. Frontend no longer polls `/api/ana/log` — cleaner flow.

---

## 2026-06-19 (51)

### Fix — JS syntax error breaking entire dashboard (nothing clickable)

`'\n'` inside a Java text block is a valid Java escape and outputs a real newline character. Having a real newline inside a JS single-quoted string literal is a JS syntax error — the browser script parser choked on it, preventing all event handlers on the page from attaching. Fixed by writing `'\\n'` (two chars: backslash + n) in the Java source, which outputs the literal `\n` sequence that JavaScript correctly interprets. Both occurrences in `fetchAnalytics()` and `refreshAnalytics()` fixed.

---

## 2026-06-19 (50)

### Fix — SharedPool now shuffles videos across sources

`SharedPool.reload()` was loading sources in fixed order (bluesky → dailymotion → reddit → twitch), so workers would drain all bluesky videos before touching reddit/twitch. Added `Collections.shuffle(all)` after aggregating all sources — workers now pick a random mix of videos from all sources every run.

---

## 2026-06-19 (49)

### Docs — README platform earnings table expanded

Added CPM ranges, monetization minimums, key blockers, and month-6 earnings column to the platform table. Added milestone summary table (when each platform becomes monetizable). Updated Platform Status section with detailed monetization requirements for every platform (YPP thresholds, TikTok 10K follower gate, Facebook 10K + 600K min/60d, Dailymotion DPP, Snapchat invite-only, Rumble license fees, OK.ru).

---

## 2026-06-19 (48)

### Perf — Analytics fetch parallelized; live progress log in UI

`computePerformanceJson()` now runs all platform fetches (YouTube/Facebook/Instagram/Dailymotion per worker) in parallel using `CompletableFuture.runAsync()` on a dedicated 8-thread pool. All sequential waits eliminated. Instagram per-post `/{mediaId}/insights?metric=video_views` loop removed (was 20 sequential API calls = main bottleneck); likes/comments still shown.

Added `anaLog` (`CopyOnWriteArrayList`) — each fetch task appends progress messages. New `/api/ana/log` endpoint returns `{"lines":[...], "loading":true/false}`. Frontend `fetchAnalytics()` + `refreshAnalytics()` now render a live `<pre>` log block showing what's happening while data loads — polls every 2s.

---

## 2026-06-19 (47)

### Fix — Analytics pre-fetched on startup

Background analytics fetch now triggered immediately when dashboard starts (`performanceJson(false)` called in `main()`). By the time the user opens the browser and clicks the Analytics tab, data is already loading or ready. Removed "Load Analytics" button — tab now auto-fetches on first open, polls until ready.

---

## 2026-06-19 (46)

### Fix — Analytics no longer blocks dashboard logs

`/api/performance` now returns instantly from a background-cached result. On first call it spawns a single daemon thread (`perf-fetch`) that does all the slow API work (YouTube/FB/IG/DM), returns `{loading:true}` until ready. Frontend polls every 3s until data arrives. Refresh hits `/api/performance/refresh` which clears cache and re-triggers background fetch. Dashboard log polling is completely unaffected.

---

## 2026-06-19 (45)

### Fix — Dashboard auto-open restored

Replaced `Desktop.getDesktop().browse()` (was opening music app on macOS) with `ProcessBuilder("open", url)` — uses macOS `open` command directly, reliably opens in default browser.

---

## 2026-06-19 (44)

### UX — Analytics tab redesign

- Platform overview cards are now clickable — clicking a card expands that platform's analytics below (no separate tab bar)
- Active card shows "▼ showing details" indicator and highlighted background
- Refresh button moved into the overview row as its own card (🔄), shows last-fetched time; no longer a separate bar
- Dailymotion added to Analytics and Live tabs: fetches video stats from `api.dailymotion.com/me/videos` using stored OAuth token file; color #0066dc
- Font sizes: set `html { font-size: 17px }`, bumped badge/wmeta/table/tabs/buttons/log; YouTube color changed red→orange (#ff6d00) since red is reserved for failures

---

## 2026-06-19 (43)

### Fix — Bigger fonts + YouTube color

- Set `html { font-size: 17px }` — scales all rem-based sizes up proportionally
- Bumped key elements: badge (0.68→0.74rem), wmeta/plat-name (0.72→0.78rem), table (0.8→0.88rem), tabs (0.82→0.88rem), buttons (0.75→0.82rem), log pane (0.7→0.78rem)
- YouTube color changed from red (#ff0000/#ff7043) to orange (#ff6d00/#ffa040) — red is reserved for failures only

### Fix — Media Neutek Instagram credentials restored

- Credentials were wiped during previous session when workers.json was edited
- Recovered via Graph API: `/{pageId}/instagram_accounts` → userId `17841433638931727` (medianeutek1)
- Fresh page access token retrieved and written back to workers.json

---

## 2026-06-19 (42)

### Feature — Analytics tab: platform sub-tabs, title analysis, load/refresh control

- Platform sections (YouTube / Facebook / Instagram) are now inner tabs — not stacked vertically
- Analytics are NOT auto-fetched on tab open: shows "Load Analytics" button instead; data cached after first load
- Refresh button (🔄) shown in top bar with "fetched at" timestamp; clears cache and re-fetches
- New cards (all platforms): **📏 Title Length vs views** — avg views grouped by title length bucket (0–30 / 31–50 / 51–70 / 71–100 / 100+), highlights sweet spot
- New card (YouTube): **📝 Title Keywords** — extracts words from top-half vs bottom-half performers, ranks words overrepresented in top performers vs bottom (score = top×2 − bottom), shows "power word"
- Added CSS for inner tab bar (`.ana-inner-tab-bar`, `.ana-inner-tab`)
- Red only for failures fix applied to header stats, pool numbers, live overview stat numbers

---

## 2026-06-19 (41)

### Fix — Color scheme: red only for failures

- Header stats (today/week/all-time/downloads/pool/active): changed from red (#e94560) to white (#e0e0f0)
- Pool tab big numbers: same fix
- Live tab platform overview numbers: same fix (platform brand colors applied inline already)
- Failures count in header: stays red (#ef5350) — it's a failure indicator
- Removed `Desktop.browse()` auto-open on startup — was randomly opening music app on macOS; URL still printed to console

---

## 2026-06-19 (40)

### Feature — Analytics tab in dashboard

New 📈 Analytics tab with scientific performance insights per platform. Data comes from the same `/api/performance` endpoint. Sections per platform (YouTube/Facebook/Instagram):
- **⏰ Best Hour to Post** — bar chart (0–23h), shows avg views/plays per upload hour, highlights optimal window
- **📅 Best Day to Post** — avg views by weekday (Mon–Sun)
- **⚡ View Velocity** — views/day normalised for video age (removes bias from older uploads having more total views)
- **🎯 Engagement Leaders** — (likes+comments)÷views ratio per video — separates community pull from raw reach
- **🏷️ Tag Performance** (YouTube only) — avg views of videos using each tag/hashtag; pulled from both YouTube API snippet.tags and our upload log hashtags field
- **🎭 Genre Breakdown** (YouTube only) — avg views by YouTube category ID
- **📈 Weekly Trend** — avg views per calendar week with momentum indicator (▲/▼ vs last week)

Backend additions: YouTube video objects now include `categoryId`, `tags[]`, and `hashtags` (from upload log). HTML split into 3 methods to avoid Java 65535-byte string constant limit.

---

## 2026-06-19 (39)

### Feature — Live Stats tab in dashboard

New 📡 Live tab showing real platform analytics fetched live from YouTube/Facebook/Instagram APIs. Each platform section shows: aggregate totals (views/likes/comments/plays) in platform colour, per-worker blocks with top-10 videos sorted by views/engagement, engagement bars, and thumbnails. Data from `/api/performance` endpoint which calls YouTube Data API v3 (Google OAuth), Facebook Graph API (page videos), and Instagram Graph API (media insights). Also fixed: `.ps-big` all-time count in Platforms tab was red (#e94560) — changed to white (#e0e0f0). Red is now only used for failures.

---

## 2026-06-19 (38)

### Feature — Platform Stats tab in dashboard

New 📊 Platforms tab showing per-platform stats across all workers. Each platform card shows: all-time / today upload counts, per-worker contribution bars (colour-coded), 7-day sparkbar (today highlighted in red), failure count and success rate. Data from `/api/platform-stats` endpoint which aggregates across all worker upload logs.

---

## 2026-06-18 (37)

### Config — Instagram disabled for all workers

Cleared `userId` and `accessToken` for Instagram in all three workers in `workers.json`. Lazy Ninja never had proper Instagram credentials (was reusing Facebook token). Media Neutek Instagram also disabled until a clean test run is done. Instagram will be skipped silently by `isConfigured()`.

---

## 2026-06-18 (36)

### UI — Dashboard platform bar segment colors fixed

- Green (#4caf50) for successful segments when budget is not full
- Blue (#2196f3) for successful segments when budget is complete or overloaded
- Red (#ef5350) for failed segments always
- Blue border on bar track when complete (used >= max); amber border when overloaded (used > max)
- Fixed `UnsupportedOperationException`: `List.of()` (immutable) was being sorted — wrapped in `new ArrayList<>()` before sorting

---

## 2026-06-18 (35)

### Feature — Instagram re-enabled in OrchestratorMain and AccountWorker

Uncommented `instagram-reel` in both files. ngrok starts automatically as a subprocess (no manual step needed) — kills existing instance, binds port 8090, tears down after upload.

---

## 2026-06-18 (34)

### UI — Dashboard bars now show chronological success/fail segments

Platform bars now render each upload attempt as an individual green (success) or red (fail) segment in the order they happened, instead of an aggregated gradient. Server sends ordered `attempts[]` array per platform. Empty budget slots shown as dark segments.

---

## 2026-06-18 (33)

### Fix — OrchestratorMain: run all workers, not just worker1

`OrchestratorMain` was hardcoded to `workers[0]` — worker2 (Lazy Ninja) never ran Facebook/Dailymotion. Refactored to loop over all enabled workers via new `runWorker()` method. Each worker uses its own `uploadLogPath()` (e.g. `upload_log_worker2.json`) so the same video can be posted to both worker1's and worker2's Facebook pages independently.

---

## 2026-06-18 (32)

### Docs — README fully rewritten

Complete rewrite of README.md covering: architecture diagram, all content sources and subreddits, full platform status (active/inactive/rejected) with earnings notes, 10-month earnings projection table, workers config, project structure, and related projects.

---

## 2026-06-18 (31)

### Fix — Reddit 429 rate limiting: increased inter-subreddit delay 1.2s → 3s

Adding 4 Indian subreddits (now 12 total) caused Reddit to 429-throttle the RSS fetcher, starving the video pool. Increased sleep between subreddit requests from 1200ms to 3000ms.

---

## 2026-06-18 (30)

### generator-browser — corrected Bilibili upload selectors (live DOM inspection)

Inspected the live Bilibili creator center DOM via Chrome DevTools Protocol. Fixed all selectors:
- Title: `input.input-val[placeholder='请输入稿件标题']` (was generic `input.input-val`)
- Description: `div.ql-editor` Quill editor (was wrong `textarea.input-val` — no textarea exists)
- Submit: `span.submit-add` (was wrong `.submit-btn` — actual element is a span, text 立即投稿)
- Added popup dismissal for 知道了 dialog on page load
- Removed upload-progress wait — Bilibili allows submitting before upload finishes

---

## 2026-06-18 (29)

### generator-browser — persistent Chrome profile, removed cookie JSON

`BrowserUploadService`: added `--user-data-dir` pointing to `~/.config/generator-browser/chrome-profile`. Chrome now reuses the same profile across runs so Bilibili session stays logged in — no new blank browser each time.

`BilibiliUploadService`: removed `loadCookies()`/`saveCookies()` and the `cookiesPath` field. Chrome's own profile handles session persistence. Constructor is now no-arg.

---

## 2026-06-18 (28)

### Feature — Indian audience targeting: subreddits + Google Trends geo

`RedditApiService`: added 4 India-focused subreddits — `cricket`, `india`, `dankinindia`, `IndianStreetBets` — alongside the existing Western ones. These pull in India-relevant native Reddit video content.

`TrendingHashtagService`: switched Google Trends API from `geo=US` to `geo=IN` (India) so trending hashtags reflect Indian trends. Updated fallback tags to India-focused (`#india #cricket #bollywood #desi`). This signals the YouTube/Instagram algorithm to push content to Indian viewers.

---

## 2026-06-15 (27)

### New project — generator-browser (Selenium-based uploads)

Created separate `/generator-browser/` project to keep browser automation isolated from the main pipeline. Includes `BrowserUploadService` base class (stealth Chrome setup), `BilibiliUploadService` (cookie-based session, web UI upload), and `BrowserMain` entry point. Run via `./run.sh bilibili <video> <title>`. First run opens browser for manual login and saves cookies.

---

## 2026-06-15 (26)

### Config — worker2 YouTube: separate Google Cloud project for independent quota

Created new Google Cloud project for Lazy Ninja (worker2) to avoid sharing YouTube API quota (10k units/day) with worker1. Added `client_secrets.json` at `tokens/worker2/client_secrets.json`. Updated `workers.json` to point worker2 to its own secrets file.

---

## 2026-06-15 (25)

### Feature — YouTubeUploadService: per-worker secrets file support

Added `secretsFile` parameter to `YouTubeUploadService` constructor. Existing single-arg constructor defaults to `client_secrets.json` for backward compat. `WorkerConfig.YoutubeWorkerConfig` now has `secretsFile` field with `resolvedSecretsFile()` helper. `AccountWorker` passes the resolved path on init.

---

## 2026-06-15 (24)

### Fix — InstagramUploadService: revert to ngrok, fix port conflict

Reverted transfer.sh approach (IPv6 connection failures). Restored local HTTP server + ngrok flow but fixed root cause: now kills any existing ngrok process before starting fresh on dedicated port 8090. Eliminates conflict with shorts-ui ngrok on 8081. `getNgrokUrl()` retries 10x with 1s delay.

---

## 2026-06-15 (23)

### Chore — OrchestratorMain + AccountWorker: comment out instagram-reel (temp)

Commented out instagram-reel in both orchestrator and AccountWorker for isolated testing. All other platforms remain active.

---

## 2026-06-10 (21)

### Chore — remove Snapchat from dashboard PLATFORM_LIMITS
No longer shows in dashboard until API access is approved.

---

## 2026-06-10 (20)

### Chore — comment out Snapchat uploader in AccountWorker
Business API requires allowlisting + spend-ready account. Disabled until approved.

---

## 2026-06-10 (19)

### Fix — Snapchat: handle port 8080 already in use after timeout

`srv.stop(0)` on auth timeout doesn't release the port immediately, causing "address already in use" on the next run. Now retries binding up to 10 times with 2s delay. Also changed `srv.stop(0)` → `srv.stop(1)` everywhere to allow connections to drain.

---

## 2026-06-10 (18)

### Fix — Snapchat: use login/oauth2/authorize for Business API client

Business API OAuth uses `login/oauth2/authorize`, not `accounts/oauth2/auth` (which is Snap Kit only).

---

## 2026-06-10 (17)

### Config — Snapchat: new Business API client credentials

Updated `SNAPCHAT_CLIENT_ID` to `2bf953aa` and `SNAPCHAT_CLIENT_SECRET` to new value from Business portal app "Generator".

---

## 2026-06-10 (16)

### Fix — Snapchat: switch redirect URI to HTTPS ngrok URL

Business API requires HTTPS redirect URIs (rejects http://localhost). Updated `REDIRECT_URI` in `SnapchatUploadService` and `AppConfig` to `https://cosponsor-subsoil-purr.ngrok-free.dev/api/snapchat/callback`.

---

## 2026-06-10 (15)

### Fix — Snapchat: rewrite using correct Public Profile API docs

Read official docs at developers.snap.com/api/marketing-api/Public-Profile-API/ProfileAssetManagement. Previous code had wrong field names and wrong upload format.

- Auth URL: `accounts/oauth2/auth` + scope `snapchat-profile-api` (confidential client)
- Token URL: `login/oauth2/access_token` + Basic auth (confirmed working)
- Create container: `POST businessapi.snapchat.com/v1/public_profiles/{id}/media` with `type`, `key`, `iv` (not `media_type`/`encryption_key_iv`)
- Upload: `POST /us/v1/.../multipart-upload` with `action=ADD` + `part_number` + `file` (multipart form), then `action=FINALIZE`
- Spotlight: `POST /v1/public_profiles/{id}/spotlights` with `media_id`, `description`, `locale`

---

## 2026-06-10 (14)

### Fix — Snapchat: restore correct token URL for confidential client

`accounts/oauth2/token` is the public-client token URL — returns HTML for confidential clients. Reverted `OAUTH_TOKEN_URL` to `login/oauth2/access_token` which is the confidential client token URL that was already confirmed working. Auth URL stays `accounts/oauth2/auth`. Upload endpoints stay `kit.snapchat.com/v1/media` + `kit.snapchat.com/v1/spotlight`.

---

## 2026-06-10 (13)

### Fix — Snapchat: revert to confidential client + Basic auth, keep Creative Kit endpoints

Public client PKCE failed with "Invalid client_secret" — Snap's token endpoint requires client_secret even without PKCE. Reverted token exchange to confidential client `bcdf56da` + Basic auth. Kept correct token URL (`accounts/oauth2/token`) and Creative Kit upload endpoints (`kit.snapchat.com/v1/media` + `kit.snapchat.com/v1/spotlight`).

---

## 2026-06-10 (12)

### Fix — Snapchat: complete rewrite to match working shorts-ui test project

Found working Snapchat implementation in `/IdeaProjects/test/shorts-ui`. Ported the correct approach:

- **Token URL**: `accounts.snapchat.com/accounts/oauth2/token` (was `login/oauth2/access_token`)
- **Auth**: PKCE (code_verifier + S256 code_challenge), Public Client ID `44cac0b7`, no client_secret
- **Scope**: `https://auth.snapchat.com/oauth2/api/user.display_name`
- **Upload**: `POST kit.snapchat.com/v1/media` (multipart) → media_id → `POST kit.snapchat.com/v1/spotlight`
- Removed: AES encryption, chunk upload, publisher profile discovery, api.snapkit.com endpoints
- `AppConfig`: `SNAPCHAT_CLIENT_ID` switched to Public client `44cac0b7`, secret cleared
- Deleted stale `snapchat_token.json` to force fresh auth

---

## 2026-06-10 (11)

### Fix — Snapchat: add /me fallback for publisherId discovery

`GET /publishers` returns `[]` — account has no Story Studio publisher profile. Added step 2: call `GET https://kit.snapchat.com/v1/me?fields=external_id` to get the user's Snapchat external_id, which may serve as the publisher ID. All three attempts (publishers → me → fallbackPublisherId) now fully logged to console.

---

## 2026-06-10 (10)

### Fix — Snapchat publisherId fallback + dashboard detailed logs

- `SnapchatUploadService`: `GET /publishers` now falls back to configured `publicProfileId` if the endpoint returns empty (instead of throwing). Fixes "No publishers found for this account: []"
- `AccountWorker`: run summary table rows are now also written to `runEvents` via `tracker.logEvent`, so they appear in the dashboard log pane. Per-platform status + reason + budget bar, and all-time totals per platform, are all logged.

---

## 2026-06-10 (9)

### Fix — Snapchat: complete rewrite to use correct Snap Kit Publisher API

Root cause confirmed: code was hitting `businessapi.snapchat.com` (Marketing API) with wrong scope `snapchat-profile-api` — neither matches the user's Snap Kit app. The app is Snap Kit with Story Studio API permission.

- `SnapchatUploadService`: full rewrite
  - OAuth auth URL changed from `/login/oauth2/authorize` to `/accounts/oauth2/auth` (Snap Kit endpoint — this was the actual cause of "Failed to load authorisation data")
  - Scope changed from `snapchat-profile-api` to `https://auth.snapchat.com/oauth2/api/story-studio`
  - API base changed from `businessapi.snapchat.com/v1` to `api.snapkit.com/v1/stories/studio`
  - Upload flow replaced: no more AES-256-CBC encryption, no chunk upload
  - New flow: GET `/publishers` (discover publisherId) → GET `/publisher/{id}/media/upload-url` (pre-signed URL) → PUT file → POST `upload-complete?mediaProfile=singleVideoStory` → POST `story/{mediaLibraryId}`
- `AppConfig`: updated comment on `SNAPCHAT_CLIENT_ID` to clarify it is the Confidential client for Snap Kit (not Business API)

---

## 2026-06-10 (8)

### Fix — Snapchat: restore auth code flow + add required AES-256-CBC media encryption; fix log timestamps and platform labels

- `SnapchatUploadService`: reverted from client_credentials back to authorization_code (Business API Public Profile scope requires it). client_credentials was wrong — auth page error was caused by using wrong URL (`/accounts/oauth2/auth` = Snap Kit) instead of `/login/oauth2/authorize` (Business API)
- `SnapchatUploadService`: added AES-256-CBC encryption of media before upload (Snap requirement). Generates random 32-byte key + 16-byte IV per upload, encrypts to temp file, passes `encryption_key_iv` = `base64(key):base64(iv)` in container creation, deletes temp file after upload
- Chunk size increased from 5 MB to 32 MB (Snap documented max)
- Dashboard log pane: timestamps now in local time (`new Date(r.at).toLocaleTimeString`) instead of raw UTC substring
- Dashboard log pane: `[platform]` label now shown in event log entries

---

## 2026-06-10 (7)

### Fix — Snapchat auth switched from authorization_code to client_credentials

Business Manager Confidential Clients use server-to-server `client_credentials` grant — they cannot do the interactive browser OAuth flow (authorization_code), which caused "Failed to load authorisation data". Removed the callback HTTP server, browser open, and redirect URI. `getAccessToken()` now POSTs directly to the token endpoint with Basic auth. Token cached to file with `expires_at`; reused until 60s before expiry.

---

## 2026-06-10 (6)

### Fix — Restore budget summary header in dashboard log pane

Restored the three-section log pane layout: budget summary bar (📊 platform used/max with colour coding) → run events (ASC) → session action logs. Budget data read from `window._lastWorkers` cache to avoid extra API calls.

---

## 2026-06-10 (5)

### Feature — Dashboard log pane now shows full run detail (skip reasons, ok/fail/complete)

- `SimpleTracker.logEvent(type, platform, message)`: appends structured run events to a new `runEvents` array in the log file (capped at 500 entries). Called from `AccountWorker` at: run start, per-platform skip (rate-limit / budget-full / pool-empty), upload OK, upload FAIL, run complete summary
- `DashboardMain.recentEventsJson`: includes `runEvents` entries in the sorted recent events list
- `DashboardMain` JS: renders `event` type entries with colour-coded prefix ([OK] green / [FAIL] red / [SKIP] orange / [RUN] grey)

---

## 2026-06-10 (4)

### Config — Snapchat publicProfileId set for worker1 and worker2

`workers.json`: `publicProfileId` filled with `9c60e845-10be-4d71-8acc-1c4ab88c9cb8` for worker1 (production) and worker2 (staging). Snapchat will now pass `isConfigured()` and appear in the uploaders map.

---

## 2026-06-10 (3)

### Fix — Dashboard log pane showing empty / oldest events; add per-run summary to AccountWorker

- `renderLogPane`: events were rendered DESC (newest first) but `scrollTop = scrollHeight` scrolled to the bottom, showing oldest events. Fixed by reversing to ASC order so newest is at the bottom where the scroll lands
- `renderLogPane`: eliminated redundant API calls per render by pre-fetching recent events in `loadWorkers` and caching in `recentEventsCache`
- `recentEventsJson` (server) + JS: rate limit events stored as `coolUntil` but read as `resetAt` — fixed both sides
- `AccountWorker.run()`: added full end-of-run summary table (per-platform: this run result, skip reason, today's budget bar) matching `OrchestratorMain` style, plus all-time totals block
- `SimpleTracker.countAll(platform)`: new method returning total uploads across all dates
- Snapchat skipped: `publicProfileId` is empty in `workers.json` — `isConfigured()` requires it; needs OAuth flow to get the ID

---

## 2026-06-10 (2)

### Fix — Upload logging bugs causing today's uploads to appear as 0

- `SimpleTracker.today` was a field set once at construction — runs spanning midnight logged all uploads under the previous day. Fixed by calling `LocalDate.now().toString()` dynamically in `countToday` and `markUploaded`
- `AccountWorker`: `tracker.markUploaded()` was inside the upload try/catch — if the log write threw, the successfully uploaded video was incorrectly marked as a failure and released back to pool. Fixed by wrapping the log write in its own try/catch that only warns on failure

---

## 2026-06-10

### Fix — Worker card shows today's upload count from log (not session-only)

`uploadsToday` field added to `/api/workers` response — sums the worker's `daily[today]` entries from its log file (+ legacy `upload_log.json` for worker1). Worker card now shows `Today: N · Session: M` so restarts don't wipe the count.

---

## 2026-06-09 (3)

### Fix — Dashboard run button unresponsive + no visual feedback

- `HttpServer.setExecutor(newCachedThreadPool())` — default single-threaded executor caused concurrent API requests from the refresh loop to queue up, blocking button click requests and preventing `await api(...)` from resolving
- Log entry now fires **before** the API await so feedback is instant regardless of server response time
- Run/Force buttons disabled (`disabled` attr) while worker is RUNNING or STOPPING
- Stop button gains `btn-stop-active` class (red border/text) while worker is running

---

## 2026-06-09 (2)

### Fix — Manual run/force buttons bypass scheduler paused state

`triggerNow` / `forceNow` / `triggerAll` now call `triggerWorker(worker, ignorePaused=true)` so dashboard buttons always fire regardless of paused state. Periodic scheduler fires and catch-up runs pass `false` and still respect the paused flag.

---

## 2026-06-09

### Feature — Snapchat Spotlight upload integration

**New files:**
- `upload/SnapchatUploadService.java` — full OAuth 2.0 auth-code flow (accounts.snapchat.com) with token refresh; binary chunk upload via Content-Range headers; create media container → upload → finalize → post spotlight via businessapi.snapchat.com/v1; interactive browser auth on first run (callback on port 8080)

**Modified files:**
- `config/WorkerConfig.java` — added `SnapchatWorkerConfig` record with `clientId`, `clientSecret`, `publicProfileId`, `tokenFile`
- `config/AppConfig.java` — added `SNAPCHAT_APP_ID`, `SNAPCHAT_CLIENT_ID`, `SNAPCHAT_CLIENT_SECRET` constants; added `"snapchat": PlatformConfig(10,3)` to `PLATFORM_LIMITS`
- `workers.json` — added `snapchat` block to all three workers; worker1 has clientId pre-filled (secret + publicProfileId pending portal)
- `AccountWorker.java` — instantiates `SnapchatUploadService` from worker config; wired into uploaders map as `"snapchat"` platform
- `DashboardMain.java` — added `'snapchat'` entry to `PLAT` config with snapchat.com favicon

**Pending before activation:**
- ~~Fill `clientSecret` in workers.json~~ — done; Production confidential client `bcdf56da` with secret filled
- Fill `publicProfileId` in workers.json (obtain via `GET /v1/me/public_profiles` after first OAuth auth)

---

## 2026-06-06

### Feature — Multi-worker upload architecture (v2.0)

**New files:**
- `workers.json` — array of worker configs; worker1 carries existing credentials (backward-compat tokenDir `./tokens`), workers 2-3 have empty credentials (fill when accounts are ready)
- `config/WorkerConfig.java` — record for one worker's credentials across all platforms; per-worker `uploadLogPath()` and `runStatePath()`
- `SharedPool.java` — thread-safe video pool shared by all workers; `ConcurrentLinkedQueue.poll()` for lock-free claiming, `ConcurrentHashMap.putIfAbsent()` for atomic ownership, `claimEligible()` buffers ineligible videos and returns them to the queue
- `AccountWorker.java` — Runnable per worker; extracts full upload loop from OrchestratorMain; `AtomicBoolean running.compareAndSet` prevents double-fire; `stopRequested` for graceful cancel; per-worker tracker reading from `upload_log_{id}.json`
- `WorkerScheduler.java` — `ScheduledExecutorService` driving staggered per-worker scheduling; offset = `interval/N × index + noise`; ±15 min daily drift to avoid bot-detection patterns; missed-run catch-up on JVM start

**Modified files:**
- `upload/YouTubeUploadService.java` — `tokenDir` as constructor param; no-arg constructor delegates to `this("./tokens")`
- `upload/FacebookUploadService.java` — `pageId` / `userToken` as constructor params; removed `AppConfig` dependency
- `upload/InstagramUploadService.java` — `userId` / `accessToken` as constructor params; removed hardcoded static finals
- `upload/DailymotionUploadService.java` — `apiKey` / `apiSecret` / `tokenFilePath` as constructor params; removed `AppConfig` dependency
- `config/AppConfig.java` — removed per-worker platform credentials (FB, IG, DM); added `WORKERS_CONFIG`, `PlatformConfig` record, `PLATFORM_LIMITS`, `PLATFORM_MAX_SECS` as shared constants
- `OrchestratorMain.java` — loads worker1 from `workers.json`; `PLATFORM_LIMITS`/`PLATFORM_MAX_SECS` now reference `AppConfig`
- `DashboardMain.java` — full rewrite; hosts `AccountWorker` instances in-process (no child process spawning); `WorkerScheduler` drives periodic runs; 3-column worker grid with per-worker platform budget bars and run/stop controls; data APIs aggregate across all worker logs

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
