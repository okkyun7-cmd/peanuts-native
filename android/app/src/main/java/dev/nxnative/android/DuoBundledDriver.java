package dev.nxnative.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * DUO: bundles the latest Turnip Duo -auto driver in assets/gpu_drivers/ (named in default.txt)
 * and installs it through GpuDriver.install on first launch or version change.
 * - Tracks the installed folder name returned by GpuDriver.install (not the zip name), so it never
 *   re-extracts on every launch.
 * - Auto-selects on Adreno 722 only once (first time), so picking System later is respected.
 * - When a newer bundled version installs, switches to it only if the previous bundled driver was
 *   currently selected, and cleans up the old folder only if neither global nor per-game settings
 *   still reference it.
 * - Exposes awaitInstall() so tapping Play immediately on first launch does not race extraction.
 */
final class DuoBundledDriver {
    private DuoBundledDriver() {}

    private static final String ASSET_DIR = "gpu_drivers";
    private static final String PREF_GPU = "duo_gpu_name";
    private static final String PREF_BUNDLED_ASSET = "duo_bundled_driver";
    private static final String PREF_BUNDLED_FOLDER = "duo_bundled_folder";
    private static final String PREF_AUTO_SELECTED = "duo_bundled_auto_selected";
    private static final CountDownLatch INSTALL_DONE = new CountDownLatch(1);

    /** Remembers the probed GPU short name so the :game process can read it without GLES. */
    static void rememberGpu(Context c, String gpuName) {
        if (gpuName == null || gpuName.isEmpty()) return;
        Prefs.of(c).edit().putString(PREF_GPU, gpuName).commit();
    }

    /** True on Retroid Pocket Duo (Adreno 722), safe from both main and :game processes. */
    static boolean isAdreno722(Context c) {
        String n = GpuGl.name();
        if (n == null || n.isEmpty()) n = Prefs.of(c).getString(PREF_GPU, "");
        return n != null && n.contains("722");
    }

    /** Waits briefly for first-launch bundled driver installation to finish before starting a game. */
    static void awaitInstall(long timeoutMs) {
        try {
            INSTALL_DONE.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Installs the bundled Turnip Duo -auto zip if present and not already installed. Returns true if selection changed. */
    static boolean installIfNeeded(Context c) {
        try {
            String assetName = readDefaultName(c);
            if (assetName == null || assetName.isEmpty()) return false;
            SharedPreferences p = Prefs.of(c);
            String prevAsset = p.getString(PREF_BUNDLED_ASSET, "");
            String prevFolder = p.getString(PREF_BUNDLED_FOLDER, "");
            boolean autoSelected = p.getBoolean(PREF_AUTO_SELECTED, false);

            GpuDriver.Info existing = prevFolder.isEmpty() ? null : findByFolder(c, prevFolder);
            if (assetName.equals(prevAsset) && existing != null) {
                return !autoSelected && tryInitialAutoSelect(c, p, existing);
            }

            String fallback = assetName.replaceAll("\\.zip$", "");
            GpuDriver.Info curSelected = GpuDriver.selected(c);
            boolean wasUsingPrevBundled = curSelected != null && !prevFolder.isEmpty()
                    && curSelected.dir.getName().equals(prevFolder);
            try (InputStream in = c.getAssets().open(ASSET_DIR + "/" + assetName)) {
                GpuDriver.Info info = GpuDriver.install(c, in, fallback);
                String newFolder = info.dir.getName();
                p.edit()
                        .putString(PREF_BUNDLED_ASSET, assetName)
                        .putString(PREF_BUNDLED_FOLDER, newFolder)
                        .commit();
                Log.i("nxnative", "DUO: installed bundled driver " + assetName + " -> " + newFolder);
                boolean changed = false;
                if (!autoSelected) {
                    changed = tryInitialAutoSelect(c, p, info);
                } else if (wasUsingPrevBundled && isSafeDriver(c, info)) {
                    GpuDriver.select(c, info);
                    changed = true;
                    Log.i("nxnative", "DUO: upgraded selected bundled driver to " + info.label());
                }
                if (!prevFolder.isEmpty() && !prevFolder.equals(newFolder) && !isReferencedAnywhere(c, p, prevFolder)) {
                    deleteRecursively(new File(GpuDriver.root(c), prevFolder));
                    Log.i("nxnative", "DUO: removed previous bundled driver folder " + prevFolder);
                }
                return changed;
            } catch (IOException e) {
                Log.w("nxnative", "DUO: bundled driver install skipped (" + assetName + "): " + e);
                return false;
            }
        } finally {
            INSTALL_DONE.countDown();
        }
    }

    private static boolean isReferencedAnywhere(Context c, SharedPreferences p, String folderName) {
        GpuDriver.Info globalSel = GpuDriver.selected(c);
        if (globalSel != null && globalSel.dir.getName().equals(folderName)) return true;
        for (Map.Entry<String, ?> e : p.getAll().entrySet()) {
            if (e.getKey() != null && e.getKey().startsWith("gpu_driver@")
                    && folderName.equals(e.getValue())) {
                return true;
            }
        }
        return false;
    }

    private static boolean tryInitialAutoSelect(Context c, SharedPreferences p, GpuDriver.Info info) {
        if (!isAdreno722(c)) return false;
        p.edit().putBoolean(PREF_AUTO_SELECTED, true).commit();
        if (GpuDriver.selected(c) != null) return false;
        if (!isSafeDriver(c, info)) {
            Log.w("nxnative", "DUO: bundled driver flagged by KnownDrivers, not auto-selecting: " + info.label());
            return false;
        }
        GpuDriver.select(c, info);
        Log.i("nxnative", "DUO: auto-selected bundled driver " + info.label() + " on Adreno 722");
        return true;
    }

    private static boolean isSafeDriver(Context c, GpuDriver.Info info) {
        return KnownDrivers.find(null, Prefs.facts(c, Recommend.SYSTEM), info.name, info.description, info.version) == null;
    }

    private static GpuDriver.Info findByFolder(Context c, String folderName) {
        for (GpuDriver.Info i : GpuDriver.installed(c)) {
            if (i.dir.getName().equals(folderName)) return i;
        }
        return null;
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String readDefaultName(Context c) {
        try (InputStream in = c.getAssets().open(ASSET_DIR + "/default.txt");
             BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line = br.readLine();
            return line == null ? null : line.trim();
        } catch (IOException e) {
            return null;
        }
    }
}
