package com.generator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;

/**
 * Thread-safe shared video pool used by all AccountWorkers.
 *
 * Design:
 * - Available videos are kept in a ConcurrentLinkedQueue (lock-free poll).
 * - Claimed map (filename → workerId) uses ConcurrentHashMap.putIfAbsent for
 *   atomic ownership assignment — no synchronized block on the hot path.
 * - claimEligible() polls candidates, buffers ineligible ones, then returns
 *   them to the queue so other workers can try them on their own platforms.
 */
public class SharedPool {

    public record VideoEntry(String source, String filename, String postId, JsonNode metadata) {}

    private final ConcurrentLinkedQueue<VideoEntry> available = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<String, String> claimed   = new ConcurrentHashMap<>(); // filename → workerId
    private final ObjectMapper mapper;

    public SharedPool(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * Reload the pool from disk. Called at the start of each run cycle.
     * Skips files already claimed in this JVM session.
     * Synchronized to prevent two concurrent reloads stomping each other.
     */
    public synchronized void reload() {
        available.clear();
        // TikTok first, then Instagram, then Dailymotion; sorted globally by views desc after load
        for (String source : List.of("tiktok", "instagram", "dailymotion")) {
            Path metaFile = Path.of(AppConfig.VIRAL_REELS_DIR, source, "metadata.json");
            if (!Files.exists(metaFile)) continue;
            try {
                JsonNode videos = mapper.readTree(metaFile.toFile());
                if (!videos.isArray()) continue;
                for (JsonNode v : videos) {
                    String file = v.path("downloadedFile").asText("");
                    if (file.isEmpty()) continue;
                    if (!Files.exists(Path.of(AppConfig.VIRAL_REELS_DIR, source, file))) continue;
                    if (claimed.containsKey(file)) continue;
                    String postId = v.path("postId").asText("");
                    available.offer(new VideoEntry(source, file, postId, v));
                }
            } catch (Exception e) {
                System.out.println("[SharedPool] Failed to load " + source + ": " + e.getMessage());
            }
        }
        // Sort by views descending — highest-view videos claimed first, regardless of source
        List<VideoEntry> all = new ArrayList<>(available);
        all.sort((a, b) -> {
            long va = a.metadata().path("engagement").path("views").asLong(0);
            long vb = b.metadata().path("engagement").path("views").asLong(0);
            return Long.compare(vb, va);
        });
        available.clear();
        available.addAll(all);
        System.out.println("[SharedPool] Reloaded — " + available.size() + " available, " + claimed.size() + " claimed");
    }

    /**
     * Lock-free claim of the first video that passes the eligibility predicate.
     * Ineligible videos are buffered and returned to the queue after the scan
     * so other workers/platforms can use them.
     *
     * @param workerId   caller's worker ID (stored in claimed map)
     * @param isEligible platform-specific eligibility check (duration, already-uploaded, etc.)
     * @return claimed VideoEntry, or null if pool is exhausted
     */
    public VideoEntry claimEligible(String workerId, Predicate<VideoEntry> isEligible) {
        List<VideoEntry> skipped = new ArrayList<>();
        VideoEntry result = null;

        VideoEntry candidate;
        while ((candidate = available.poll()) != null) {
            // Already claimed by another worker (race condition after reload)
            if (claimed.containsKey(candidate.filename())) continue;

            if (!isEligible.test(candidate)) {
                skipped.add(candidate); // not eligible for this platform — return later
                continue;
            }

            // Atomic claim — putIfAbsent returns null only if key was absent
            if (claimed.putIfAbsent(candidate.filename(), workerId) == null) {
                result = candidate;
                break;
            }
            // Lost the race to another worker — just continue
        }

        // Return skipped videos so other workers/platforms can use them
        for (VideoEntry e : skipped) {
            if (!claimed.containsKey(e.filename())) available.offer(e);
        }

        return result;
    }

    /** Release a claim — called when a video should be retried by another worker. */
    public void release(String filename) {
        claimed.remove(filename);
    }

    // ── Stats for dashboard ────────────────────────────────────────────────

    public int availableCount() { return available.size(); }
    public int claimedCount()   { return claimed.size(); }
    public int totalSize()      { return available.size() + claimed.size(); }

    /**
     * Count available videos whose discoveredVia contains at least one of the given niche keywords.
     * Videos with no discoveredVia tag always count (pre-niche downloads).
     * Returns availableCount() when nicheKeywords is empty.
     */
    public int availableCountForNiche(java.util.List<String> nicheKeywords) {
        if (nicheKeywords == null || nicheKeywords.isEmpty()) return available.size();
        int count = 0;
        for (VideoEntry v : available) {
            String via = v.metadata().path("discoveredVia").asText("").toLowerCase();
            if (via.isEmpty()) { count++; continue; }
            for (String kw : nicheKeywords) {
                if (via.contains(kw.toLowerCase())) { count++; break; }
            }
        }
        return count;
    }

    public String getOwner(String filename) { return claimed.get(filename); }
}
