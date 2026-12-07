package com.snapsync.client;

import com.snapsync.Config;
import com.snapsync.SnapshotSync;
import com.snapsync.core.Hashing;
import com.snapsync.core.Manifest;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Applies a snapshot: compares local files against the manifest, downloads only what differs,
 * then installs everything atomically per file.
 *
 * <p>Two levels of parallelism, for two different bottlenecks:
 * <ul>
 *   <li>Blob downloads use {@link ParallelDownloader} (ranged, multi-connection).</li>
 *   <li>Independent blobs are fetched concurrently too, so many small files do not serialise.</li>
 * </ul>
 */
public final class SnapshotSyncer {

    /**
     * Absolute locations a sync must never write into, whatever the server packs.
     *
     * <p>This is deliberately a short list of things that are <i>not</i> sync payload: the
     * mod's own state, and the JVM/tooling directories that mods trip over. Every real
     * game-content folder is allowed - including {@code shaderpacks}, {@code schematics},
     * {@code patchouli_books}, {@code itemscroller} and anything a new mod invents - because
     * the whole point is that the server decides what to distribute.
     *
     * <p>Note what is <b>not</b> here any more: {@code saves} was removed because PvP/minigame
     * servers genuinely synchronise adventure maps, and refusing it silently broke those
     * setups. It stays out of the default {@code includeFolders} so nobody gets world data
     * pushed by accident, but an admin who asks for it gets it.
     */
    private static final List<String> FORBIDDEN_PREFIXES = List.of(
            "snapsync/"   // our own repo/cache/state - self-clobbering would corrupt the sync
    );

    private static volatile boolean running;

    private SnapshotSyncer() {
    }

    public static boolean isRunning() {
        return running;
    }

    public static void startAsync() {
        startAsync(ClientOfferHandler.get());
    }

    /**
     * Starts a sync for an explicitly supplied update, with no Minecraft connection involved.
     *
     * <p>This is the pre-join path: the player pressed Update on the multiplayer screen, the
     * manifest was fetched over plain HTTP, and there is no offer packet anywhere. Everything
     * after this point is shared with the in-game path.
     */
    public static void startAsync(ClientOfferHandler.PendingUpdate pending) {
        if (running) {
            SnapshotSync.LOGGER.info("Sync already in progress");
            return;
        }

        if (pending == null) {
            message("snapsync.chat.nothing_to_sync");
            return;
        }

        running = true;

        Thread worker = new Thread(() -> {
            try {
                sync(pending);
            } catch (Throwable t) {
                SnapshotSync.LOGGER.error("Sync failed", t);
                message("snapsync.chat.sync_failed");
            } finally {
                running = false;
            }
        }, "SnapshotSync-Sync");
        worker.setDaemon(true);
        worker.start();
    }

    private static void sync(ClientOfferHandler.PendingUpdate pending) throws Exception {
        Manifest manifest = pending.manifest();
        Path gameDir = gameDir();
        String base = "http://" + pending.host() + ":" + pending.port();

        // Filtering happens before anything is downloaded or hashed. Skipping only at install
        // time would leave the "unchanged" test below permanently false for those paths, so
        // every single update would re-download the whole config folder.
        boolean ignoreConfig = SyncPreferences.ignoresConfig(
                SyncPreferences.keyFor(pending.host(), pending.port()));

        // --- 1. work out what is missing or different -------------------------
        Map<String, String> local = LocalState.expectedHashes();
        Map<String, String> blobsToFetch = new ConcurrentHashMap<>();
        List<Map.Entry<String, String>> toInstall = new ArrayList<>();

        for (Map.Entry<String, String> e : manifest.files().entrySet()) {
            String path = e.getKey();
            String want = e.getValue();

            if (!isAllowed(path)) {
                SnapshotSync.LOGGER.warn("Manifest entry rejected by client policy: {}", path);
                continue;
            }

            if (SyncPreferences.isIgnored(path, ignoreConfig)) {
                continue;
            }

            Path target = gameDir.resolve(path).normalize();
            if (!target.startsWith(gameDir.normalize())) {
                SnapshotSync.LOGGER.warn("Refusing path escape: {}", path);
                continue;
            }

            toInstall.add(e);

            // Trust the recorded state only if the file still matches what we wrote.
            boolean unchanged = want.equals(local.get(path))
                    && Files.isRegularFile(target)
                    && want.equals(Hashing.sha256Hex(target));

            if (!unchanged) {
                blobsToFetch.putIfAbsent(want, path);
            }
        }

        SnapshotSync.LOGGER.info("Sync: {} entries{} , {} unique blob(s) to download",
                toInstall.size(),
                ignoreConfig ? " (config/ left alone by player choice)" : "",
                blobsToFetch.size());

        // --- 2. download blobs in parallel ------------------------------------
        Path blobCache = Path.of(SnapshotSync.CACHE, "blobs");
        Files.createDirectories(blobCache);

        if (!blobsToFetch.isEmpty()) {
            fetchBlobs(base, blobsToFetch, blobCache);
        }

        // --- 3. install -------------------------------------------------------
        // Jars cannot be replaced while the game runs (Windows keeps them open), so they are
        // staged and installed by a helper script after the process exits. Everything else is
        // an ordinary file and is written immediately.
        int installed = 0;
        List<String> incomplete = new ArrayList<>();
        List<String> removedNow = new ArrayList<>();
        Set<String> deferredRemovals = new LinkedHashSet<>();
        Map<String, Path> deferred = new LinkedHashMap<>();
        Set<String> desired = manifest.files().keySet();

        for (Map.Entry<String, String> e : toInstall) {
            String path = e.getKey();
            String sha = e.getValue();

            Path cached = blobCache.resolve(sha);
            Path target = gameDir.resolve(path).normalize();

            if (Files.isRegularFile(target) && sha.equals(Hashing.sha256Hex(target))) {
                continue;
            }

            if (!Files.isRegularFile(cached)) {
                SnapshotSync.LOGGER.warn("Blob {} missing from cache; skipping {}", sha, path);
                incomplete.add(path);
                continue;
            }

            if (DeferredApplier.needsDeferral(path)) {
                deferred.put(path, cached);
                continue;
            }

            Files.createDirectories(target.getParent());
            Files.copy(cached, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            installed++;
        }

        // --- 3b. remove files this snapshot no longer publishes -----------------
        // A renamed jar would otherwise sit beside its replacement. FancyModLoader keeps only
        // one jar per mod id and picks it by version, falling back to file-name order when the
        // versions are equal - so a stale file can silently win and the client then runs code
        // the server does not have.
        for (String stale : staleFiles(gameDir, desired, ignoreConfig)) {
            if (DeferredApplier.needsDeferral(stale)) {
                deferredRemovals.add(stale);
                continue;
            }

            Path target = gameDir.resolve(stale).normalize();
            try {
                Files.deleteIfExists(target);
                removedNow.add(stale);
            } catch (IOException ex) {
                // A file we cannot delete is not a reason to fail the whole sync.
                SnapshotSync.LOGGER.warn("Could not remove obsolete file {}", stale, ex);
            }
        }

        int staged = 0;
        if (!deferred.isEmpty() || !deferredRemovals.isEmpty()) {
            // Only blobs that made it into the cache are staged, so this cannot silently
            // drop a jar - anything missing was already counted in {@code incomplete}.
            staged = DeferredApplier.stage(deferred, deferredRemovals, gameDir);
        }

        // --- 4. record what we applied ---------------------------------------
        // Record the server manifest only when every file really is in place. Claiming files we
        // could not obtain would make the next join compare two identical root hashes, report
        // "up to date", and leave the player permanently short of mods - which is exactly how a
        // single undownloadable file became a disconnect.
        //
        // The ignored paths are dropped from what we record, so a later join recomputes the
        // same trimmed hash on both sides and does not report a phantom update. The files
        // themselves are untouched on disk: re-enabling config updates simply makes the next
        // sync see a mismatch and download them again.
        if (incomplete.isEmpty()) {
            LocalState.save(effectiveManifest(manifest, ignoreConfig));
        } else {
            SnapshotSync.LOGGER.warn(
                    "Sync incomplete: {} file(s) could not be applied; not recording the snapshot "
                            + "so the next attempt retries them: {}",
                    incomplete.size(), incomplete);
        }

        SnapshotSync.LOGGER.info(
                "Sync complete: {} file(s) installed now, {} jar(s) staged for install after exit, "
                        + "{} file(s) removed now, {} file(s) queued for removal after exit, "
                        + "{} file(s) missing, root now {}",
                installed, staged, removedNow.size(), deferredRemovals.size(),
                incomplete.size(), manifest.rootHash());

        if (!incomplete.isEmpty()) {
            message("snapsync.chat.sync_incomplete", installed, incomplete.size());
        } else if (staged > 0) {
            message("snapsync.chat.applied_now", installed, staged);
            message("snapsync.chat.quit_normally");
        } else if (installed > 0) {
            message("snapsync.chat.applied_only", installed);
        } else if (!removedNow.isEmpty() || !deferredRemovals.isEmpty()) {
            message("snapsync.chat.removed_only",
                    removedNow.size() + deferredRemovals.size());
        } else {
            message("snapsync.chat.up_to_date");
        }

        if (ignoreConfig) {
            message("snapsync.chat.config_skipped");
        }
    }

    /**
     * {@code manifest} with the ignored paths removed, for recording what was actually applied.
     *
     * <p>The snapshot id and creation time are preserved: they identify the server's snapshot,
     * and only the file set is trimmed to reflect the client's choice.
     */
    private static Manifest effectiveManifest(Manifest manifest, boolean ignoreConfig) {
        if (!ignoreConfig) {
            return manifest;
        }

        Map<String, String> kept = new java.util.TreeMap<>();
        for (Map.Entry<String, String> e : manifest.files().entrySet()) {
            if (!SyncPreferences.isIgnored(e.getKey(), true)) {
                kept.put(e.getKey(), e.getValue());
            }
        }
        return new Manifest(manifest.snapshotId(), manifest.createdAt(), kept);
    }

    /**
     * Files this client previously received from a server but which the current snapshot no
     * longer publishes.
     *
     * <h2>Why the previous manifest, and not a directory scan</h2>
     * The applied manifest is the only record of what <i>we</i> put on disk. Scanning the
     * folder instead would sweep up files the player installed by hand, a different server's
     * mods, or a pack's own bundled jars - none of which this mod has any business deleting.
     * So a removal candidate must satisfy all of:
     * <ul>
     *   <li>it is in the last manifest we applied,</li>
     *   <li>it is <b>not</b> in the new one,</li>
     *   <li>its content still hashes to what we wrote (the player did not edit it),</li>
     *   <li>and its name is still inside a folder the server is allowed to control.</li>
     * </ul>
     */
    private static List<String> staleFiles(Path gameDir, Set<String> desired, boolean ignoreConfig) {
        List<String> stale = new ArrayList<>();
        Manifest previous = LocalState.load();
        if (previous == null) {
            return stale;
        }

        for (Map.Entry<String, String> e : previous.files().entrySet()) {
            String path = e.getKey();
            if (desired.contains(path) || !isAllowed(path)) {
                continue;
            }

            // The player asked us to stay out of config/. Removing a file there because the
            // server dropped it is still touching config/, so it is skipped along with the
            // updates - the two halves of "leave my config alone" must not disagree.
            if (SyncPreferences.isIgnored(path, ignoreConfig)) {
                continue;
            }

            Path target = gameDir.resolve(path).normalize();
            if (!target.startsWith(gameDir.normalize()) || !Files.isRegularFile(target)) {
                continue;
            }

            try {
                // Edited by the player? Then it is theirs now, not ours - leave it alone.
                if (!e.getValue().equals(Hashing.sha256Hex(target))) {
                    SnapshotSync.LOGGER.info(
                            "Keeping {}: modified locally, not removing", path);
                    continue;
                }
            } catch (Exception ex) {
                SnapshotSync.LOGGER.warn("Could not hash {} while checking for removal", path, ex);
                continue;
            }

            stale.add(path);
        }

        return stale;
    }

    private static void fetchBlobs(String base, Map<String, String> blobs, Path cache) throws Exception {
        int threads = Math.min(Math.max(1, Config.maxParallelConnections), blobs.size());
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "SnapshotSync-Blob");
            t.setDaemon(true);
            return t;
        });

        AtomicInteger ok = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (Map.Entry<String, String> e : blobs.entrySet()) {
                String sha = e.getKey();
                Path out = cache.resolve(sha);

                if (Files.isRegularFile(out) && sha.equals(Hashing.sha256Hex(out))) {
                    ok.incrementAndGet();
                    continue;
                }

                futures.add(pool.submit(() -> {
                    ParallelDownloader downloader = new ParallelDownloader(base);
                    downloader.fetch(sha, -1, out);
                    ok.incrementAndGet();
                    return null;
                }));
            }

            // One broken blob must not cancel the whole update: report it and let the install
            // step skip just that file. Aborting here means the player gets nothing at all -
            // and is then disconnected for missing the very mods we failed to install.
            List<String> failed = new ArrayList<>();
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    failed.add(cause.toString());
                    SnapshotSync.LOGGER.warn("Blob download failed: {}", cause.toString());
                }
            }

            if (!failed.isEmpty()) {
                SnapshotSync.LOGGER.warn("Fetched {}/{} blob(s), {} failed",
                        ok.get(), blobs.size(), failed.size());
            } else {
                SnapshotSync.LOGGER.info("Fetched {}/{} blob(s)", ok.get(), blobs.size());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Client-side write policy: a relative path that does not try to leave the game directory
     * and is not in a forbidden area.
     *
     * <p>Path traversal is checked here as well as on the server, because the manifest comes
     * over the network and must not be trusted.
     */
    private static boolean isAllowed(String path) {
        if (path.isEmpty() || path.startsWith("/") || path.contains(":") || path.contains("\\")) {
            return false;
        }

        for (String part : path.split("/")) {
            if ("..".equals(part) || ".".equals(part)) {
                return false;
            }
        }

        String lower = path.toLowerCase(java.util.Locale.ROOT);
        for (String forbidden : FORBIDDEN_PREFIXES) {
            if (lower.startsWith(forbidden)) {
                return false;
            }
        }
        return true;
    }

    static Path gameDir() {
        return Minecraft.getInstance().gameDirectory.toPath().toAbsolutePath().normalize();
    }

    /** Sends a localised chat line; the key is resolved on the client. */
    private static void message(String key, Object... args) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.sendSystemMessage(Component.translatable(key, args));
        }
    }
}
