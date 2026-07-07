package com.generator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Schedules N AccountWorkers with staggered intervals.
 *
 * Scheduling strategy:
 *  - Dailymotion allows 12 uploads/day → base interval = 2 hours
 *  - Each worker gets offset = interval/N * workerIndex + random noise (0–5 min)
 *  - Daily drift of ±15 min prevents platform bot-detection via synchronized timing
 *  - On startup, if now - lastRunTime > interval × 1.5, a catch-up run is triggered
 *    staggered 2–5 min apart per worker
 */
public class WorkerScheduler {

    private static final long BASE_INTERVAL_MS = 2 * 60 * 60 * 1000L; // 2 hours
    private static final long NOISE_MAX_MS      =     5 * 60 * 1000L; // up to 5 min noise
    // 22-min stagger between catch-up fires — gives worker N-1 enough time to finish
    // downloading (TikTok Playwright takes 10–15 min) before the next worker starts,
    // so workers 2 and 3 find a populated pool instead of exiting immediately.
    private static final long CATCHUP_GAP_MS    =    22 * 60 * 1000L; // ~22 min between catch-up starts

    private final List<AccountWorker> workers;
    private final ObjectMapper        mapper;
    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(1, r -> {
                Thread t = new Thread(r, "worker-scheduler");
                t.setDaemon(true);
                return t;
            });
    private final ExecutorService            workerPool;
    private final AtomicBoolean              started = new AtomicBoolean(false);
    private final AtomicBoolean              paused  = new AtomicBoolean(false);
    // Workers that were manually stopped — scheduler skips auto-triggers until cleared
    private final java.util.Set<String>      manuallyStopped = ConcurrentHashMap.newKeySet();
    // workerId → epoch-ms of next scheduled fire
    private final Map<String, Long>          nextRunAt = new ConcurrentHashMap<>();
    // workerId → epoch-ms of last actual trigger
    private final Map<String, Long>          lastFiredAt = new ConcurrentHashMap<>();
    private final Map<String, Long>          periodMsMap = new ConcurrentHashMap<>();

    public WorkerScheduler(List<AccountWorker> workers, ObjectMapper mapper) {
        this.workers    = workers;
        this.mapper     = mapper;
        this.workerPool = Executors.newFixedThreadPool(workers.size(), r -> {
            Thread t = new Thread(r, "account-worker-" + workers.size());
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Start the scheduler. Safe to call multiple times — only acts on first call.
     * Also checks for missed runs and queues catch-up tasks.
     */
    public void start() {
        if (!started.compareAndSet(false, true)) return;
        loadPaused();
        int n = workers.size();
        Random rnd = new Random();

        // Per-worker staggered schedule
        for (int i = 0; i < n; i++) {
            AccountWorker worker = workers.get(i);

            // Missed run catch-up: if last run was more than 1.5× the interval ago, run immediately
            long lastRunMs = readLastRunMs(worker);
            long msSinceLast = System.currentTimeMillis() - lastRunMs;
            long catchUpDelayMs = (long) (i * CATCHUP_GAP_MS) + rnd.nextInt(60_000); // stagger catch-ups

            if (lastRunMs == 0 || msSinceLast > BASE_INTERVAL_MS * 1.5) {
                System.out.println("[Scheduler] Missed run detected for " + worker.workerId()
                        + " — catch-up in " + (catchUpDelayMs / 1000) + "s");
                scheduler.schedule(() -> triggerWorker(worker, false), catchUpDelayMs, TimeUnit.MILLISECONDS);
            }

            // Normal periodic schedule — each worker offset by interval/N + noise
            long offsetMs  = (BASE_INTERVAL_MS / n) * i;
            long noiseMs   = (long) (rnd.nextDouble() * NOISE_MAX_MS);
            long driftMs   = (long) ((rnd.nextDouble() * 2 - 1) * 15 * 60_000); // ±15 min daily drift
            long firstFireMs = offsetMs + noiseMs;

            final long period = BASE_INTERVAL_MS + driftMs;
            periodMsMap.put(worker.workerId(), period);
            nextRunAt.put(worker.workerId(), System.currentTimeMillis() + firstFireMs);

            System.out.printf("[Scheduler] %s: first fire in %.1f min, then every ~%.1f min%n",
                    worker.workerId(),
                    firstFireMs / 60_000.0,
                    period / 60_000.0);

            scheduler.scheduleAtFixedRate(() -> {
                    nextRunAt.put(worker.workerId(),
                            System.currentTimeMillis() + periodMsMap.getOrDefault(worker.workerId(), BASE_INTERVAL_MS));
                    triggerWorker(worker, false);
                },
                firstFireMs, period, TimeUnit.MILLISECONDS);
        }
    }

    /** Trigger a specific worker immediately (manual run, respects budget). Ignores paused state. */
    public void triggerNow(String workerId) {
        manuallyStopped.remove(workerId);
        workers.stream().filter(w -> w.workerId().equals(workerId))
                .findFirst().ifPresent(w -> triggerWorker(w, true));
    }

    /** Trigger a specific worker immediately, bypassing daily budget. Ignores paused state. */
    public void forceNow(String workerId) {
        manuallyStopped.remove(workerId);
        workers.stream().filter(w -> w.workerId().equals(workerId))
                .findFirst().ifPresent(w -> { w.setForceNextRun(); triggerWorker(w, true); });
    }

    /** Trigger all workers immediately, staggered 30 s apart. Ignores paused state. */
    public void triggerAll() {
        for (int i = 0; i < workers.size(); i++) {
            AccountWorker w = workers.get(i);
            scheduler.schedule(() -> triggerWorker(w, true), (long) i * 30_000, TimeUnit.MILLISECONDS);
        }
    }

    /** Stop a specific worker gracefully and prevent the scheduler from re-firing it. */
    public void stopWorker(String workerId) {
        manuallyStopped.add(workerId);
        workers.stream().filter(w -> w.workerId().equals(workerId))
                .findFirst().ifPresent(AccountWorker::requestStop);
        System.out.println("[Scheduler] " + workerId + " manually stopped — will not auto-fire until triggered.");
    }

    public void pause()  { paused.set(true);  System.out.println("[Scheduler] Paused.");   persistPaused(); }
    public void resume() { paused.set(false); System.out.println("[Scheduler] Resumed."); persistPaused(); }
    public boolean isPaused() { return paused.get(); }

    private static final Path SCHED_STATE = Path.of("./media/.scheduler_state.json");

    private void persistPaused() {
        try {
            Files.createDirectories(SCHED_STATE.getParent());
            ObjectNode n = mapper.createObjectNode();
            n.put("paused", paused.get());
            mapper.writeValue(SCHED_STATE.toFile(), n);
        } catch (Exception e) {
            System.out.println("[Scheduler] Failed to persist state: " + e.getMessage());
        }
    }

    private void loadPaused() {
        try {
            if (!Files.exists(SCHED_STATE)) return;
            JsonNode n = mapper.readTree(SCHED_STATE.toFile());
            if (n.path("paused").asBoolean(false)) {
                paused.set(true);
                System.out.println("[Scheduler] Restored paused state from disk.");
            }
        } catch (Exception ignored) {}
    }

    /** Epoch-ms of next scheduled fire for the given worker, or 0 if unknown. */
    public long getNextRunAt(String workerId) { return nextRunAt.getOrDefault(workerId, 0L); }

    public void shutdown() {
        scheduler.shutdownNow();
        workerPool.shutdownNow();
    }

    // ── Internal ─────────────────────────────────────────────────────────

    private void triggerWorker(AccountWorker worker, boolean ignorePaused) {
        if (!ignorePaused && paused.get()) {
            System.out.println("[Scheduler] Paused — skipping trigger for " + worker.workerId());
            return;
        }
        if (!ignorePaused && manuallyStopped.contains(worker.workerId())) {
            System.out.println("[Scheduler] " + worker.workerId() + " manually stopped — skipping auto-trigger");
            return;
        }
        if (worker.isDisabled()) {
            System.out.println("[Scheduler] " + worker.workerId() + " disabled — skipping");
            return;
        }
        if (worker.isRunning()) {
            System.out.println("[Scheduler] " + worker.workerId() + " already running — skipping");
            return;
        }
        long now = System.currentTimeMillis();
        lastFiredAt.put(worker.workerId(), now);
        System.out.println("[Scheduler] Triggering " + worker.workerId()
                + " at " + Instant.ofEpochMilli(now).atZone(ZoneId.of("UTC"))
                        .format(DateTimeFormatter.ofPattern("HH:mm:ss")) + " UTC");
        workerPool.submit(worker);
        writeLastRunMs(worker, now);
    }

    /** Read last run timestamp from the worker's state file (epoch ms). */
    private long readLastRunMs(AccountWorker worker) {
        try {
            Path stateFile = Path.of(worker.workerId().equals("worker1")
                    ? "./media/.run_state_worker1" : "./media/.run_state_" + worker.workerId());
            // Reuse the config's runStatePath if we have access — hardcode pattern here since
            // AccountWorker doesn't expose it directly (WorkerConfig does but we only have worker)
            if (!Files.exists(stateFile)) return 0;
            ObjectNode state = (ObjectNode) mapper.readTree(stateFile.toFile());
            return state.path("lastRunMs").asLong(0);
        } catch (Exception e) { return 0; }
    }

    private void writeLastRunMs(AccountWorker worker, long ms) {
        try {
            Path stateFile = Path.of("./media/.run_state_" + worker.workerId());
            Files.createDirectories(stateFile.getParent());
            ObjectNode state = Files.exists(stateFile)
                    ? (ObjectNode) mapper.readTree(stateFile.toFile())
                    : mapper.createObjectNode();
            state.put("lastRunMs", ms);
            state.put("lastRunAt", Instant.ofEpochMilli(ms).toString());
            mapper.writerWithDefaultPrettyPrinter().writeValue(stateFile.toFile(), state);
        } catch (Exception e) {
            System.out.println("[Scheduler] Failed to write state for " + worker.workerId() + ": " + e.getMessage());
        }
    }
}
