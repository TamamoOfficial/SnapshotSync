package com.snapsync.client;

import com.snapsync.SnapshotSync;
import com.snapsync.core.Hashing;
import com.snapsync.core.Manifest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-server choices about what the client is willing to let the server overwrite.
 *
 * <h2>The problem this solves</h2>
 * A dedicated server and its clients must agree on mods, but they very much do <i>not</i> need
 * to agree on {@code config/}: that folder holds render distance, keybinds, UI scale and a long
 * tail of personal preferences. Force-overwriting all of it every update silently resets
 * settings the player spent time on, and there is no way to tell it was this mod that did it.
 *
 * <h2>Why "ignore config" cannot simply skip the folder</h2>
 * "Is this client up to date" is answered by comparing one aggregate hash of the whole
 * manifest. If ignored paths were skipped during install but still counted in that hash, the
 * two sides would never match again and the client would report an update available on every
 * single join - forever. So the set of ignored paths is applied <b>before</b> the hash is
 * computed on both sides. That is what {@link #effectiveRoot} is for.
 *
 * <p>The choice is stored per server address: two servers have different packs, and a decision
 * about one must not leak into the other.
 */
public final class SyncPreferences {

    /** Every config path starts with this, which is the whole granularity of the feature. */
    public static final String CONFIG_PREFIX = "config/";

    private static final Path FILE = Path.of(SnapshotSync.STATE, "sync-preferences.txt");

    /** serverKey -> true when the player asked us to leave config/ alone. */
    private static final Map<String, Boolean> IGNORE_CONFIG = new LinkedHashMap<>();

    private static boolean loaded;

    private SyncPreferences() {
    }

    /** Stable key for one server: its address and port, lower-cased. */
    public static String keyFor(String host, int port) {
        String h = host == null ? "" : host.trim().toLowerCase(java.util.Locale.ROOT);
        return h + ":" + port;
    }

    /** True when config/ must be left untouched for this server. */
    public static synchronized boolean ignoresConfig(String key) {
        load();
        return IGNORE_CONFIG.getOrDefault(key, false);
    }

    /** Records the player's choice. Passing false forgets the entry entirely. */
    public static synchronized void setIgnoresConfig(String key, boolean ignore) throws IOException {
        load();
        if (ignore) {
            IGNORE_CONFIG.put(key, true);
        } else {
            IGNORE_CONFIG.remove(key);
        }
        save();
    }

    /** True when {@code path} is excluded by this preference set. */
    public static boolean isIgnored(String path, boolean ignoreConfig) {
        return ignoreConfig && path.startsWith(CONFIG_PREFIX);
    }

    /**
     * Root hash of {@code manifest} with the ignored paths removed.
     *
     * <p>Both sides must use this same function - the client to record what it applied, and the
     * client again to compare against the server - or the comparison is meaningless. Note what
     * is <i>not</i> passed in: the server's manifest is never trimmed for sending, because a
     * player who later re-enables config updates must be able to see those files again.
     */
    public static String effectiveRoot(Manifest manifest, boolean ignoreConfig) {
        if (manifest == null) {
            return "";
        }
        if (!ignoreConfig) {
            return manifest.rootHash();
        }

        Map<String, String> kept = new java.util.TreeMap<>();
        for (Map.Entry<String, String> e : manifest.files().entrySet()) {
            if (!isIgnored(e.getKey(), true)) {
                kept.put(e.getKey(), e.getValue());
            }
        }
        return Hashing.rootHash(kept);
    }

    /** Number of files that a sync would actually touch, after the preference is applied. */
    public static int countEffective(Manifest manifest, boolean ignoreConfig) {
        if (manifest == null) {
            return 0;
        }
        if (!ignoreConfig) {
            return manifest.files().size();
        }
        int n = 0;
        for (String path : manifest.files().keySet()) {
            if (!isIgnored(path, true)) {
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ storage

    /** One {@code key=true} line per server that opted out. */
    private static void load() {
        if (loaded) {
            return;
        }
        loaded = true;

        if (!Files.isRegularFile(FILE)) {
            return;
        }

        try {
            for (String line : Files.readAllLines(FILE)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                if (Boolean.parseBoolean(trimmed.substring(eq + 1).trim())) {
                    IGNORE_CONFIG.put(trimmed.substring(0, eq).trim(), true);
                }
            }
        } catch (IOException e) {
            // A broken preference file must never block an update: fall back to "update all".
            SnapshotSync.LOGGER.warn("Could not read sync preferences at {}", FILE, e);
        }
    }

    private static void save() throws IOException {
        Files.createDirectories(FILE.getParent());
        StringBuilder sb = new StringBuilder();
        sb.append("# Servers whose config/ folder this client does not update.\n");
        sb.append("# Delete a line to let the next update overwrite config/ again.\n");
        for (String key : IGNORE_CONFIG.keySet()) {
            sb.append(key).append("=true\n");
        }
        Files.writeString(FILE, sb.toString());
    }
}
