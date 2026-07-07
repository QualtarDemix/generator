package com.generator.service;

import com.generator.config.AppConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Applies randomised visual + audio transformations before every upload to break
 * perceptual hash (pHash) and audio fingerprinting.
 *
 * Without this, all 3 workers upload the same raw TikTok pixel stream.
 * Platforms detect this as a "repost network" and silently throttle distribution
 * across all channels — the Shorts never escape the initial test batch (Wave 1).
 *
 * Transformations applied per upload:
 *   1. Random crop (10–20px per edge) + scale back to 1080x1920  — breaks pixel hash
 *   2. 50% chance of horizontal mirror flip                       — completely changes hash
 *   3. Semi-transparent watermark overlay (top-left, 0.75 opacity) — brand recall
 *   4. Brand audio sting mixed at start (0.8 relative volume)    — breaks audio fingerprint
 *
 * Asset resolution (worker-specific first, shared fallback):
 *   ./assets/{workerId}_watermark.png  or  ./assets/watermark.png
 *   ./assets/{workerId}_sting.mp3      or  ./assets/sting.mp3
 *
 * If FFmpeg fails for any reason, the original unmodified path is returned — upload
 * continues safely, just without transformation.
 */
public class VideoProcessor {

    private static final Path   ASSETS_DIR    = Path.of("./assets");
    private static final Path   PROCESSED_DIR = Path.of(AppConfig.MEDIA_DIR + "/processed");
    private static final Random RND           = new Random();

    /**
     * Process the video for upload. Returns a new temp file path.
     * Caller MUST call {@link #cleanup(Path, Path)} after the upload completes or fails.
     * On any error, returns {@code input} unchanged so the upload can still proceed.
     */
    public static Path process(Path input, String workerId) {
        return process(input, workerId, null);
    }

    /**
     * Process the video for upload with optional narration audio overlay.
     *
     * @param narrationAudio if non-null, replaces original audio with narration at full volume;
     *                       original video audio is ducked to 15% as ambient background.
     *                       Used for the "cursed" niche where AI-generated narration replaces TikTok audio.
     */
    public static Path process(Path input, String workerId, Path narrationAudio) {
        try {
            Files.createDirectories(PROCESSED_DIR);

            // Unique per worker+video so concurrent workers don't collide
            String outName = workerId + "_" + input.getFileName().toString();
            Path   output  = PROCESSED_DIR.resolve(outName);
            Files.deleteIfExists(output);

            boolean flip  = RND.nextBoolean();
            int     cropX = 10 + RND.nextInt(11); // 10–20 px
            int     cropY = 10 + RND.nextInt(11); // 10–20 px

            Path watermark = resolveAsset(workerId + "_watermark.png", "watermark.png");
            // When narration is provided, skip the brand sting — narration IS the audio track
            Path sting = narrationAudio != null ? null : resolveAsset(workerId + "_sting.mp3", "sting.mp3");

            // Input index assignments: video=0, narration/watermark/sting shift indices
            boolean hasNarration = narrationAudio != null && Files.exists(narrationAudio);
            // Input order: 0=video, 1=narration(if any), then watermark, then sting
            int narrationIdx = hasNarration ? 1 : -1;
            int wmIdx        = watermark != null ? (hasNarration ? 2 : 1) : -1;
            int stingIdx     = sting != null ? (watermark != null ? (hasNarration ? 3 : 2) : (hasNarration ? 2 : 1)) : -1;

            List<String> cmd = new ArrayList<>();
            cmd.add(resolveBin("ffmpeg"));
            cmd.add("-y");
            cmd.add("-i"); cmd.add(input.toAbsolutePath().toString());
            if (hasNarration) { cmd.add("-i"); cmd.add(narrationAudio.toAbsolutePath().toString()); }
            if (watermark != null) { cmd.add("-i"); cmd.add(watermark.toAbsolutePath().toString()); }
            if (sting     != null) { cmd.add("-i"); cmd.add(sting.toAbsolutePath().toString()); }
            cmd.add("-filter_complex");
            cmd.add(buildFilterComplex(flip, cropX, cropY, watermark != null, sting != null, hasNarration, wmIdx, stingIdx, narrationIdx));
            cmd.add("-map"); cmd.add("[vout]");
            cmd.add("-map"); cmd.add("[aout]");
            cmd.add("-c:v"); cmd.add("libx264");
            cmd.add("-preset"); cmd.add("fast");
            cmd.add("-crf");   cmd.add("23");
            cmd.add("-c:a");   cmd.add("aac");
            cmd.add("-b:a");   cmd.add("128k");
            cmd.add("-movflags"); cmd.add("+faststart");
            cmd.add(output.toAbsolutePath().toString());

            System.out.printf("[VideoProcessor/%s] crop=%dpx flip=%s watermark=%s sting=%s narration=%s → %s%n",
                    workerId, cropX, flip, watermark != null, sting != null, hasNarration, output.getFileName());

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process proc   = pb.start();
            String  ffOut  = new String(proc.getInputStream().readAllBytes());
            int     exit   = proc.waitFor();

            if (exit != 0 || !Files.exists(output) || Files.size(output) < 1024) {
                System.out.println("[VideoProcessor/" + workerId + "] FFmpeg failed (exit=" + exit
                        + ") — using original");
                // Print only error lines to avoid log spam
                ffOut.lines()
                     .filter(l -> l.contains("Error") || l.contains("Invalid") || l.contains("No such"))
                     .limit(5)
                     .forEach(l -> System.out.println("[VideoProcessor/" + workerId + "] " + l));
                Files.deleteIfExists(output);
                return input;
            }

            System.out.println("[VideoProcessor/" + workerId + "] done → " + output.getFileName());
            return output;

        } catch (Exception e) {
            System.out.println("[VideoProcessor/" + workerId + "] error: " + e.getMessage()
                    + " — using original");
            return input;
        }
    }

    /**
     * Delete the processed temp file after upload. Safe to call even if processing
     * fell back to the original (checks path equality before deleting).
     */
    public static void cleanup(Path processed, Path original) {
        if (processed != null && !processed.equals(original)) {
            try { Files.deleteIfExists(processed); }
            catch (Exception ignored) {}
        }
    }

    // ── Filter graph ─────────────────────────────────────────────────────────

    private static String buildFilterComplex(boolean flip, int cropX, int cropY,
                                             boolean hasWatermark, boolean hasSting,
                                             boolean hasNarration,
                                             int wmIdx, int stingIdx, int narrationIdx) {
        StringBuilder f = new StringBuilder();

        // ── Video: crop → scale → pad → optional flip ──────────────────────
        // crop removes cropX px from left+right, cropY px from top+bottom
        // scale+pad normalises to exactly 1080x1920 regardless of input size
        f.append("[0:v]")
         .append("crop=iw-").append(cropX * 2).append(":ih-").append(cropY * 2)
         .append(":").append(cropX).append(":").append(cropY)
         .append(",scale=1080:1920:force_original_aspect_ratio=decrease")
         .append(",pad=1080:1920:(ow-iw)/2:(oh-ih)/2:black");
        if (flip) f.append(",hflip");

        // ── Watermark overlay ───────────────────────────────────────────────
        if (hasWatermark) {
            f.append("[vcropped];\n");
            // Scale watermark to 120px wide, force RGBA, set opacity to 0.75
            f.append("[").append(wmIdx).append(":v]")
             .append("scale=120:-1,format=rgba,colorchannelmixer=aa=0.75[wm];\n");
            f.append("[vcropped][wm]overlay=10:10[vout]");
        } else {
            f.append("[vout]");
        }

        f.append(";\n");

        // ── Audio: narration overlay OR brand sting OR passthrough ──────────
        if (hasNarration) {
            // Narration mode (cursed niche): duck original audio to 15%, mix narration at full volume.
            // Narration is the story — original TikTok audio becomes ambient background.
            // duration=first = match video length; narration loops if shorter (apad handles silence after).
            f.append("[0:a]aformat=sample_fmts=fltp:sample_rates=44100:channel_layouts=stereo,volume=0.15[orig_a];\n");
            f.append("[").append(narrationIdx).append(":a]")
             .append("aformat=sample_fmts=fltp:sample_rates=44100:channel_layouts=stereo,volume=1.0,apad[narr_a];\n");
            f.append("[orig_a][narr_a]amix=inputs=2:duration=first[aout]");
        } else if (hasSting) {
            f.append("[0:a]aformat=sample_fmts=fltp:sample_rates=44100:channel_layouts=stereo[orig_a];\n");
            f.append("[").append(stingIdx).append(":a]")
             .append("aformat=sample_fmts=fltp:sample_rates=44100:channel_layouts=stereo[sting_a];\n");
            f.append("[orig_a][sting_a]amix=inputs=2:duration=first:weights=1 0.8[aout]");
        } else {
            f.append("[0:a]aformat=sample_fmts=fltp:sample_rates=44100:channel_layouts=stereo[aout]");
        }

        return f.toString();
    }

    // ── Utilities ─────────────────────────────────────────────────────────────

    /** Worker-specific asset first, shared fallback second, null if neither exists. */
    private static Path resolveAsset(String workerFile, String sharedFile) {
        Path w = ASSETS_DIR.resolve(workerFile);
        if (Files.exists(w)) return w;
        Path s = ASSETS_DIR.resolve(sharedFile);
        if (Files.exists(s)) return s;
        return null;
    }

    private static String resolveBin(String name) {
        for (String prefix : new String[]{"/opt/homebrew/bin/", "/usr/local/bin/"}) {
            java.io.File f = new java.io.File(prefix + name);
            if (f.canExecute()) return f.getAbsolutePath();
        }
        return name;
    }
}
