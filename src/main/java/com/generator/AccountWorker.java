package com.generator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.SharedPool.VideoEntry;
import com.generator.config.AppConfig;
import com.generator.config.AppConfig.PlatformConfig;
import com.generator.config.WorkerConfig;
import com.generator.service.MetadataHumanizerService;
import com.generator.service.MetadataHumanizerService.HumanizedMeta;
import com.generator.service.TrendingHashtagService;
import com.generator.upload.*;
import okhttp3.OkHttpClient;

import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One upload worker bound to a single set of platform credentials.
 * Multiple AccountWorkers share a single SharedPool and run concurrently.
 *
 * Thread-safety:
 *  - running.compareAndSet(false, true) prevents double-fire
 *  - stopRequested is polled between platforms so the worker exits cleanly
 *  - All public state (status, counts, last error) is updated via Atomics
 */
public class AccountWorker implements Runnable {

    public enum Status { IDLE, RUNNING, STOPPING, ERROR, DISABLED }

    @FunctionalInterface
    interface UploadFn {
        String upload(Path video, String title, String description, String hashtags) throws Exception;
    }

    private final WorkerConfig config;
    private final SharedPool   pool;
    private final ObjectMapper mapper;
    private final OkHttpClient client;

    // Shared across all workers — only one download runs at a time
    private static final AtomicBoolean downloadInProgress = new AtomicBoolean(false);

    private final AtomicBoolean           running       = new AtomicBoolean(false);
    private final AtomicBoolean           stopRequested = new AtomicBoolean(false);
    private final AtomicBoolean           forceNextRun  = new AtomicBoolean(false);
    private final AtomicBoolean           disabled      = new AtomicBoolean(false);
    private final AtomicReference<Status> status        = new AtomicReference<>(Status.IDLE);
    private final AtomicInteger           uploadCount   = new AtomicInteger(0);
    private final AtomicReference<String> lastError     = new AtomicReference<>("");
    private final AtomicReference<String> lastRunAt     = new AtomicReference<>("");

    public AccountWorker(WorkerConfig config, SharedPool pool, ObjectMapper mapper, OkHttpClient client) {
        this.config = config;
        this.pool   = pool;
        this.mapper = mapper;
        this.client = client;
        // Seed in-memory counter from persisted log so dashboard shows correct total on startup,
        // not 0 every time the process restarts.
        try {
            java.nio.file.Path logPath = java.nio.file.Path.of(config.uploadLogPath());
            if (java.nio.file.Files.exists(logPath)) {
                com.fasterxml.jackson.databind.JsonNode log = mapper.readTree(logPath.toFile());
                int total = 0;
                for (com.fasterxml.jackson.databind.JsonNode day : log.path("daily"))
                    for (com.fasterxml.jackson.databind.JsonNode count : day)
                        total += count.asInt(0);
                uploadCount.set(total);
            }
        } catch (Exception ignored) {}
    }

    // ── Public state (read by dashboard / scheduler) ─────────────────────

    public String workerId()   { return config.id(); }
    public String workerName() { return config.name(); }
    public Status getStatus()  { return status.get(); }
    public int    uploadCount(){ return uploadCount.get(); }
    public String lastError()  { return lastError.get(); }
    public String lastRunAt()  { return lastRunAt.get(); }
    public boolean isRunning() { return running.get(); }

    /** Signal the worker to finish the current platform and then exit. */
    public void requestStop() {
        stopRequested.set(true);
        status.compareAndSet(Status.RUNNING, Status.STOPPING);
    }

    /** Next run will bypass daily budget limits. */
    public void setForceNextRun() { forceNextRun.set(true); }

    public boolean isDisabled() { return disabled.get(); }
    public void disable() { disabled.set(true);  status.set(Status.DISABLED); }
    public void enable()  { disabled.set(false); status.compareAndSet(Status.DISABLED, Status.IDLE); }

    // ── Main run loop ─────────────────────────────────────────────────────

    @Override
    public void run() {
        if (disabled.get()) {
            System.out.println("[" + config.id() + "] Disabled — skipping run.");
            return;
        }
        if (!running.compareAndSet(false, true)) {
            System.out.println("[" + config.id() + "] Already running — skipping trigger.");
            return;
        }
        stopRequested.set(false);
        status.set(Status.RUNNING);
        String runId = config.id() + "-" + System.currentTimeMillis();
        lastRunAt.set(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        System.out.println("[" + config.id() + "] Run started  runId=" + runId);
        // tracker not available yet — logEvent called after tracker is created below

        try {
            OrchestratorMain.SimpleTracker tracker = new OrchestratorMain.SimpleTracker(
                    Path.of(config.uploadLogPath()), mapper);
            tracker.logEvent("run", null, "Run started  runId=" + runId);

            // Instantiate services from per-worker credentials
            YouTubeUploadService youtube = new YouTubeUploadService(config.youtube().tokenDir(), config.youtube().resolvedSecretsFile());
            if ("bhojpuri".equals(config.niche())) youtube.setDefaultLanguage("hi");
            youtube.setMadeForKids(false); // never MFK — disables recommendations and comments for adult audiences
            String ytCategory = AppConfig.NICHE_YOUTUBE_CATEGORY.getOrDefault(
                    config.niche() != null ? config.niche() : "", "24");
            youtube.setCategoryId(ytCategory);

            FacebookUploadService facebook = (config.facebook() != null && config.facebook().isConfigured())
                    ? new FacebookUploadService(client, mapper,
                            config.facebook().pageId(), config.facebook().userToken())
                    : null;

            // Instagram Content Publishing API requires the Facebook Page access token, not a separate IG token.
            // Use the FB page token always; fall back to IG-specific token only if no FB config.
            String igToken = (config.facebook() != null && config.facebook().isConfigured())
                    ? config.facebook().userToken()
                    : (config.instagram() != null ? config.instagram().accessToken() : null);
            InstagramUploadService instagram = (config.instagram() != null && config.instagram().isConfigured() && igToken != null)
                    ? new InstagramUploadService(client, mapper,
                            config.instagram().userId(), igToken)
                    : null;

            DailymotionUploadService dailymotion = (config.dailymotion() != null && config.dailymotion().isConfigured())
                    ? new DailymotionUploadService(client, mapper,
                            config.dailymotion().apiKey(),
                            config.dailymotion().apiSecret(),
                            config.dailymotion().resolvedTokenFile())
                    : null;

            // com.generator.upload.SnapchatUploadService snapchat =
            //         (config.snapchat() != null && config.snapchat().isConfigured())
            //         ? new com.generator.upload.SnapchatUploadService(client, mapper,
            //                 config.snapchat().clientId(),
            //                 config.snapchat().clientSecret(),
            //                 config.snapchat().publicProfileId(),
            //                 config.snapchat().resolvedTokenFile())
            //         : null;
            com.generator.upload.SnapchatUploadService snapchat = null;

            TrendingHashtagService   trending  = new TrendingHashtagService(client, mapper);
            MetadataHumanizerService humanizer = new MetadataHumanizerService(client, mapper);

            java.util.Set<String> disabledPlats = new java.util.HashSet<>(config.disabledPlatforms());
            if (!disabledPlats.isEmpty())
                System.out.println("[" + config.id() + "] Disabled platforms: " + disabledPlats);

            Map<String, UploadFn> uploaders = new LinkedHashMap<>();
            if (!disabledPlats.contains("youtube-short")) uploaders.put("youtube-short",  (p, t, d, h) -> youtube.uploadShort(p, t, d, h));
            if (!disabledPlats.contains("youtube-video"))  uploaders.put("youtube-video",  (p, t, d, h) -> youtube.uploadVideo(p, t, d, h));
            if (instagram   != null && !disabledPlats.contains("instagram-reel"))  uploaders.put("instagram-reel", (p, t, d, h) -> instagram.uploadReel(p, t, d, h));
            if (facebook    != null && !disabledPlats.contains("facebook-reel"))   uploaders.put("facebook-reel",  (p, t, d, h) -> facebook.uploadReel(p, t, d, h));
            if (facebook    != null && !disabledPlats.contains("facebook-video"))  uploaders.put("facebook-video", (p, t, d, h) -> facebook.uploadVideo(p, t, d, h));
            if (dailymotion != null && !disabledPlats.contains("dailymotion"))     uploaders.put("dailymotion",    (p, t, d, h) -> dailymotion.upload(p, t, d, h));
            // if (snapchat != null) uploaders.put("snapchat", (p, t, d, h) -> snapchat.upload(p, t, d, h));

            boolean forceBudget = forceNextRun.getAndSet(false) || "true".equals(System.getProperty("force.budget"));
            boolean isManual    = "true".equals(System.getProperty("manual"));
            int delayMinMs = isManual ? 0      : 25_000;
            int delayMaxMs = isManual ? 1      : 120_000;
            Random rnd     = new Random();

            String trendingHashtags = trending.getTrendingHashtags();

            // Per-run caches — avoids calling Groq/ffprobe twice for the same file
            Map<String, HumanizedMeta> metaCache = new HashMap<>();
            Map<String, Integer>       durCache  = new HashMap<>();

            // Per-run stats for end-of-run summary
            Map<String, List<String>> runSuccesses        = new LinkedHashMap<>();
            Map<String, List<String>> runFailures         = new LinkedHashMap<>();
            Map<String, Set<String>>  platformSkipReasons = new LinkedHashMap<>();

            // Build niche keyword list early — needed for the niche-aware pool check below.
            java.util.List<String> nicheKwsEarly = config.niche() != null && !config.niche().isBlank()
                ? AppConfig.NICHE_KEYWORDS.getOrDefault(config.niche(), java.util.List.of())
                : java.util.List.of();

            // Clean up stale files before checking pool size.
            // cleanOldVideos() was previously only called inside downloadViral(), which only ran
            // when pool < 3. If the pool stayed above 3 with old files, cleanup never happened
            // and no fresh content was ever downloaded. Run cleanup unconditionally here first.
            if (downloadInProgress.compareAndSet(false, true)) {
                try { Main.cleanOldVideos(); } finally { downloadInProgress.set(false); }
            }

            pool.reload();

            // Trigger download when:
            //   (a) total pool < 3, OR
            //   (b) this worker's niche has 0 eligible videos (even if other niches have plenty)
            // Without (b), off-niche videos in the pool would prevent a download even though
            // this worker can't claim anything (e.g. 11 yt_trending "Anirudh Ravichander" videos
            // blocking worker1 from ever seeing new cricket content).
            int nicheAvail = pool.availableCountForNiche(nicheKwsEarly);
            System.out.println("[" + config.id() + "] Pool: " + pool.availableCount()
                    + " total, " + nicheAvail + " niche-eligible");
            if (pool.availableCount() < 3 || nicheAvail < 1) {
                if (downloadInProgress.compareAndSet(false, true)) {
                    System.out.println("[" + config.id() + "] Pool empty — triggering download...");
                    status.set(Status.RUNNING);
                    try {
                        Main.downloadViral();
                    } catch (Exception dlEx) {
                        System.out.println("[" + config.id() + "] Download error: " + dlEx.getMessage());
                    } finally {
                        downloadInProgress.set(false);
                    }
                    pool.reload();
                } else {
                    // Another worker is downloading — wait up to 20 min then re-check.
                    // TikTok Playwright scrape takes 10–15 min; 5-min timeout was too short
                    // and caused workers 2/3 to bail with an empty pool.
                    System.out.println("[" + config.id() + "] Pool empty, download already in progress — waiting...");
                    for (int i = 0; i < 240 && downloadInProgress.get() && !stopRequested.get(); i++) {
                        Thread.sleep(5000);
                    }
                    pool.reload();
                }
            }

            for (String platform : uploaders.keySet()) {
                if (stopRequested.get()) {
                    System.out.println("[" + config.id() + "] Stop requested — exiting loop");
                    break;
                }

                // Platform-level budget gate
                if (!forceBudget && tracker.isRateLimited(platform)) {
                    String msg = "rate-limited until " + tracker.getRateLimitResetStr(platform);
                    System.out.println("[" + config.id() + "][" + platform + "] " + msg);
                    platformSkipReasons.computeIfAbsent(platform, k -> new LinkedHashSet<>()).add(msg);
                    tracker.logEvent("skip", platform, msg);
                    continue;
                }
                PlatformConfig cfg = AppConfig.PLATFORM_LIMITS.get(platform);
                if (!forceBudget && cfg != null && tracker.countToday(platform) >= cfg.dailyMax()) {
                    String msg = "daily budget full (" + cfg.dailyMax() + "/day)";
                    System.out.println("[" + config.id() + "][" + platform + "] " + msg);
                    platformSkipReasons.computeIfAbsent(platform, k -> new LinkedHashSet<>()).add(msg);
                    tracker.logEvent("skip", platform, msg);
                    continue;
                }

                // Duration cap for short-form platforms (captured as effectively-final for lambda)
                Integer maxSec = AppConfig.PLATFORM_MAX_SECS.get(platform);

                // Build niche keyword list once (null/empty = no filter)
                java.util.List<String> nicheKws = config.niche() != null && !config.niche().isBlank()
                    ? AppConfig.NICHE_KEYWORDS.getOrDefault(config.niche(), java.util.List.of())
                    : java.util.List.of();

                // Pass 1: claim a video that matches this worker's niche
                VideoEntry claimed = pool.claimEligible(config.id(), candidate -> {
                    if (candidate.source().equals(platform)) return false;
                    // Never upload instagram-sourced videos to Facebook or Instagram — Content ID risk
                    if ("instagram".equals(candidate.source()) &&
                        (platform.startsWith("facebook") || platform.startsWith("instagram"))) return false;
                    if (tracker.isUploaded(candidate.filename(), platform))       return false;
                    if (tracker.isUploadedByPostId(candidate.postId(), platform)) return false;
                    if (tracker.hasFailed(candidate.filename(), platform))        return false;
                    // Cross-worker dedup: skip if ANY other worker already uploaded this file to the same platform
                    if (isUploadedByAnyOtherWorker(candidate.filename(), platform)) return false;
                    // Niche filter: skip videos whose discoveredVia doesn't match this worker's niche.
                    // Videos with no discoveredVia (pre-Phase-1 downloads) pass through always.
                    if (!nicheKws.isEmpty()) {
                        String via = candidate.metadata().path("discoveredVia").asText("").toLowerCase();
                        if (!via.isEmpty() && nicheKws.stream().noneMatch(via::contains)) return false;
                    }
                    if (maxSec != null || true) { // always check min duration
                        int dur = durCache.computeIfAbsent(candidate.filename(), k -> {
                            int d = candidate.metadata().path("durationSeconds").asInt(0);
                            return d > 0 ? d : probeDuration(
                                    Path.of(AppConfig.VIRAL_REELS_DIR, candidate.source(), candidate.filename()));
                        });
                        if (dur > 0 && dur < 30) return false; // skip sub-30s videos — too short for algorithm
                        if (maxSec != null && dur > 0 && dur > maxSec) return false;
                    }
                    return true;
                });

                // No fallback — if niche pool is empty, skip this platform.
                // Uploading wrong-niche content poisons the channel's identity and
                // confuses the algorithm about what the channel is about.
                boolean isFallback = false;
                if (claimed == null && !nicheKws.isEmpty()) {
                    System.out.println("[" + config.id() + "][" + platform + "] niche pool empty — skipping (no fallback)");
                }

                if (claimed == null) {
                    System.out.println("[" + config.id() + "][" + platform + "] pool exhausted for this platform");
                    platformSkipReasons.computeIfAbsent(platform, k -> new LinkedHashSet<>()).add("pool empty");
                    tracker.logEvent("skip", platform, "pool empty / no eligible video");
                    continue;
                }

                Path videoPath = Path.of(AppConfig.VIRAL_REELS_DIR, claimed.source(), claimed.filename());

                // Humanize metadata (Groq call — cached per file+fallback-flag across platforms)
                String metaCacheKey = claimed.filename() + (isFallback ? ":fallback" : "");
                if (!metaCache.containsKey(metaCacheKey)) {
                    String origTitle = claimed.metadata().path("title").asText(
                            claimed.postId().isEmpty() ? "video" : claimed.postId());
                    String origDesc  = claimed.metadata().path("description").asText(null);
                    List<String> origTags = new ArrayList<>();
                    for (JsonNode ht : claimed.metadata().path("hashtags")) origTags.add(ht.asText());
                    try {
                        metaCache.put(metaCacheKey,
                                humanizer.humanize(origTitle, origDesc, origTags, trendingHashtags,
                                        config.niche(), isFallback));
                    } catch (Exception humEx) {
                        System.out.println("[" + config.id() + "][" + platform + "] humanizer failed: "
                                + humEx.getMessage());
                        pool.release(claimed.filename());
                        continue;
                    }
                }
                HumanizedMeta meta = metaCache.get(metaCacheKey);

                // Title collision check — if this title was already used on this platform,
                // re-call Groq with higher temperature and the used titles list to force a unique angle.
                java.util.Set<String> usedTitlesOnPlatform = tracker.getUsedTitles(platform);
                if (usedTitlesOnPlatform.contains(meta.title().trim().toLowerCase())) {
                    System.out.println("[" + config.id() + "][" + platform + "] title collision — re-humanizing: " + meta.title());
                    String origTitle = claimed.metadata().path("title").asText(claimed.postId());
                    String origDesc  = claimed.metadata().path("description").asText(null);
                    List<String> origTags = new ArrayList<>();
                    for (JsonNode ht : claimed.metadata().path("hashtags")) origTags.add(ht.asText());
                    try {
                        HumanizedMeta fresh = humanizer.humanize(origTitle, origDesc, origTags,
                                trendingHashtags, config.niche(), isFallback, usedTitlesOnPlatform);
                        metaCache.put(metaCacheKey, fresh);
                        meta = fresh;
                        System.out.println("[" + config.id() + "][" + platform + "] new title: " + meta.title());
                    } catch (Exception ignored) {}
                }

                System.out.println("[" + config.id() + "][" + platform + "] uploading " + claimed.filename());
                System.out.println("[" + config.id() + "] Title: " + meta.title());

                int delaySec = (delayMinMs + rnd.nextInt(Math.max(1, delayMaxMs - delayMinMs))) / 1000;
                if (delaySec > 0) {
                    System.out.printf("[%s][%s] waiting %ds...%n", config.id(), platform, delaySec);
                    for (int s = 0; s < delaySec; s++) {
                        if (stopRequested.get()) break;
                        Thread.sleep(1000);
                    }
                }
                if (stopRequested.get()) { pool.release(claimed.filename()); break; }

                // Break perceptual hash + audio fingerprint before upload.
                // Each call applies a fresh random crop/flip so the same source video
                // looks distinct across workers AND across platforms within the same worker.
                Path uploadPath = com.generator.service.VideoProcessor.process(videoPath, config.id());
                try {
                    String url = uploaders.get(platform).upload(
                            uploadPath, meta.title(), meta.description(), meta.hashtags());
                    // Log write is separate — a write failure must not undo a successful upload
                    try {
                        tracker.markUploaded(claimed.filename(), claimed.postId(), platform,
                                meta.title(), meta.description(), meta.hashtags(), url);
                    } catch (Exception logEx) {
                        System.out.println("[" + config.id() + "][WARN] log write failed for "
                                + claimed.filename() + ": " + logEx.getMessage());
                    }
                    uploadCount.incrementAndGet();
                    runSuccesses.computeIfAbsent(platform, k -> new ArrayList<>()).add(meta.title());
                    tracker.logEvent("ok", platform, platform + " → " + url + "  \"" + meta.title() + "\"");
                    System.out.println("[" + config.id() + "][OK] " + platform + " -> " + url);
                    // Release the claim so the same video can be used for other platforms
                    // later in this run or by other workers. The per-platform isUploaded
                    // checks in the predicate prevent any double-uploading.
                    pool.release(claimed.filename());
                    // Auto-set thumbnail + pinned comment on YouTube uploads
                    if (platform.startsWith("youtube")) {
                        String videoId = YouTubeUploadService.extractVideoId(url);
                        if (videoId != null) {
                            // Set downloaded thumbnail if available
                            String thumbFile = claimed.metadata().path("thumbnailUrl").asText("");
                            if (!thumbFile.isEmpty() && !thumbFile.startsWith("http")) {
                                java.nio.file.Path thumbPath = java.nio.file.Path.of(
                                    AppConfig.VIRAL_REELS_DIR, claimed.source(), thumbFile);
                                youtube.setThumbnail(videoId, thumbPath);
                            }
                            // Pinned comment
                            if (meta.pinnedComment() != null && !meta.pinnedComment().isBlank())
                                youtube.postComment(videoId, meta.pinnedComment());
                        }
                    }

                } catch (Exception e) {
                    String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    System.out.println("[" + config.id() + "][FAIL] " + platform + "/" + claimed.filename()
                            + ": " + errMsg);
                    runFailures.computeIfAbsent(platform, k -> new ArrayList<>()).add(meta.title() + " — " + errMsg);
                    tracker.logEvent("fail", platform, platform + " FAILED: " + errMsg);
                    try { tracker.markFailed(claimed.filename(), platform, meta.title(), errMsg); }
                    catch (Exception ignored) {}
                    pool.release(claimed.filename()); // let another worker retry

                    if (OrchestratorMain.isRateLimitError(errMsg)) {
                        Instant resetAt = OrchestratorMain.nextResetTime(platform, Instant.now());
                        try { tracker.markRateLimited(platform, resetAt); } catch (Exception ignored2) {}
                        System.out.println("[" + config.id() + "] rate-limited on " + platform
                                + " until " + resetAt.atZone(ZoneId.of("UTC"))
                                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + " UTC");
                    }
                } finally {
                    // Always delete the processed temp file — never leave orphaned files in media/processed/
                    com.generator.service.VideoProcessor.cleanup(uploadPath, videoPath);
                }
            }

            status.set(Status.IDLE);

            // ── If nothing uploaded, pool is fully consumed — download now ─
            // availableCountForNiche() counts files on disk regardless of upload
            // status, so it can show "5 niche eligible" when all 5 are already
            // uploaded to every platform. A run with 0 uploads is the reliable
            // signal that fresh content is needed.
            int totalOkEarly = runSuccesses.values().stream().mapToInt(List::size).sum();
            if (totalOkEarly == 0 && downloadInProgress.compareAndSet(false, true)) {
                System.out.println("[" + config.id() + "] 0 uploads this run — pool exhausted, triggering download...");
                new Thread(() -> {
                    try { Main.downloadViral(); }
                    catch (Exception e) {
                        System.out.println("[" + config.id() + "] Background download failed: " + e.getMessage());
                    } finally {
                        downloadInProgress.set(false);
                    }
                }, "bg-download-" + config.id()).start();
            }

            // ── Run summary ───────────────────────────────────────────────
            int totalFailed = runFailures.values().stream().mapToInt(List::size).sum();
            int totalOk     = runSuccesses.values().stream().mapToInt(List::size).sum();
            System.out.println("\n" + "=".repeat(60));
            System.out.println("  [" + config.id() + "] Run complete — "
                    + totalOk + " uploaded · " + totalFailed + " failed · runId=" + runId);
            System.out.printf("  %-18s  %-14s  %-36s  %s%n", "Platform", "This run", "Why skipped / error", "Today");
            System.out.println("  " + "-".repeat(84));
            for (String plat : uploaders.keySet()) {
                PlatformConfig pc  = AppConfig.PLATFORM_LIMITS.get(plat);
                int used    = tracker.countToday(plat);
                int max     = pc != null ? pc.dailyMax() : 0;
                String bar  = max > 0 ? "[" + "#".repeat(used) + ".".repeat(Math.max(0, max - used)) + "] " + used + "/" + max : "";
                List<String> ok  = runSuccesses.getOrDefault(plat, List.of());
                List<String> bad = runFailures.getOrDefault(plat, List.of());
                Set<String>  why = platformSkipReasons.getOrDefault(plat, Set.of());
                String runStatus, reason = "";
                if (!ok.isEmpty() && bad.isEmpty()) {
                    runStatus = "✓ " + ok.size() + " ok";
                } else if (ok.isEmpty() && !bad.isEmpty()) {
                    runStatus = "✗ " + bad.size() + " failed";
                    String first = bad.get(0); int dash = first.lastIndexOf(" — ");
                    String err = dash >= 0 ? first.substring(dash + 3) : first;
                    reason = err.length() > 36 ? err.substring(0, 33) + "..." : err;
                } else if (!ok.isEmpty()) {
                    runStatus = "✓ " + ok.size() + " / ✗ " + bad.size();
                    String first = bad.get(0); int dash = first.lastIndexOf(" — ");
                    String err = dash >= 0 ? first.substring(dash + 3) : first;
                    reason = err.length() > 36 ? err.substring(0, 33) + "..." : err;
                } else if (!forceBudget && tracker.isRateLimited(plat)) {
                    runStatus = "⛔ rate-limited";
                    reason = "resets " + tracker.getRateLimitResetStr(plat);
                } else if (!forceBudget && pc != null && used >= pc.dailyMax()) {
                    runStatus = "● budget-full";
                } else {
                    runStatus = "– skipped";
                    reason = why.isEmpty() ? "pool empty" : String.join(", ", why);
                    if (reason.length() > 36) reason = reason.substring(0, 33) + "...";
                }
                System.out.printf("  %-18s  %-14s  %-36s  %s%n", plat, runStatus, reason, bar);
                String summary = runStatus + (reason.isEmpty() ? "" : " — " + reason)
                        + (bar.isEmpty() ? "" : "  " + bar);
                tracker.logEvent("run", plat, summary);
            }

            // ── Overall totals ────────────────────────────────────────────
            System.out.println();
            System.out.println("  Overall totals (all-time, this worker):");
            int grandTotal = 0;
            for (String plat : uploaders.keySet()) {
                int total = tracker.countAll(plat);
                grandTotal += total;
                if (total > 0) {
                    System.out.printf("    %-18s  %d uploads total%n", plat, total);
                    tracker.logEvent("run", plat, "all-time: " + total + " uploads");
                }
            }
            System.out.println("    " + "-".repeat(32));
            System.out.printf("    %-18s  %d uploads total%n", "ALL PLATFORMS", grandTotal);
            System.out.println("  " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            System.out.println("=".repeat(60));
            tracker.logEvent("run", null, "Run complete — " + totalOk + " uploaded · " + totalFailed + " failed · all-time: " + grandTotal);

        } catch (Exception e) {
            lastError.set(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            status.set(Status.ERROR);
            System.out.println("[" + config.id() + "] Run FAILED: " + lastError.get());
        } finally {
            running.set(false);
            // Ensure STOPPING always resolves to IDLE so the dashboard doesn't stay stuck
            status.compareAndSet(Status.STOPPING, Status.IDLE);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    /**
     * Returns true if any OTHER worker's upload log records this file as already uploaded
     * to the given platform. Prevents the same source video appearing on multiple channels.
     */
    private boolean isUploadedByAnyOtherWorker(String filename, String platform) {
        // Known worker IDs — check all logs except our own
        for (String otherId : new String[]{"worker1", "worker2", "worker3"}) {
            if (otherId.equals(config.id())) continue;
            java.nio.file.Path logPath = java.nio.file.Path.of("./media/upload_log_" + otherId + ".json");
            if (!java.nio.file.Files.exists(logPath)) continue;
            try {
                com.fasterxml.jackson.databind.JsonNode log = mapper.readTree(logPath.toFile());
                com.fasterxml.jackson.databind.JsonNode entries = log.path("uploads").path(filename);
                if (!entries.isArray()) continue;
                for (com.fasterxml.jackson.databind.JsonNode e : entries) {
                    String p = e.path("platform").asText("");
                    if (platform.equals(p)) return true;
                    // Also check exclusive siblings
                    java.util.Set<String> excl = OrchestratorMain.SimpleTracker.EXCLUSIVE_PLATFORMS
                            .getOrDefault(platform, java.util.Set.of());
                    if (excl.contains(p)) return true;
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    private static int probeDuration(Path videoPath) {
        try {
            ProcessBuilder pb = new ProcessBuilder(resolveBin("ffprobe"),
                    "-v", "error", "-show_entries", "format=duration",
                    "-of", "default=noprint_wrappers=1:nokey=1",
                    videoPath.toAbsolutePath().toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return 0;
            }
            return (int) Double.parseDouble(new String(p.getInputStream().readAllBytes()).trim());
        } catch (Exception e) { return 0; }
    }

    private static String resolveBin(String name) {
        for (String prefix : new String[]{"/opt/homebrew/bin/", "/usr/local/bin/"}) {
            java.io.File f = new java.io.File(prefix + name);
            if (f.canExecute()) return f.getAbsolutePath();
        }
        return name;
    }

}
