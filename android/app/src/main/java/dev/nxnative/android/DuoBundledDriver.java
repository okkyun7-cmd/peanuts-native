package dev.nxnative.android;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * DUO: bundles the latest Turnip Duo -auto driver in assets/gpu_drivers/ (named in default.txt)
 * and installs it through GpuDriver.install on first launch or version change. Auto-selects it
 * only on Adreno 722 when the user has not chosen a driver and it is not flagged by KnownDrivers.
 */
final class DuoBundledDriver {
    private DuoBundledDriver() {}

    private static final String ASSET_DIR = "gpu_drivers";
    private static final String PREF_GPU = "duo_gpu_name";
    private static final String PREF_BUNDLED = "duo_bundled_driver";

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

    /** Installs the bundled Turnip Duo -auto zip if present and not already installed. */
    static void installIfNeeded(Context c) {
        String assetName = readDefaultName(c);
        if (assetName == null || assetName.isEmpty()) return;
        String installedTag = Prefs.of(c).getString(PREF_BUNDLED, "");
        String fallback = assetName.replaceAll("\\.zip$", "");
        GpuDriver.Info existing = findByFolderOrName(c, fallback);
        if (assetName.equals(installedTag) && existing != null) {
            autoSelectIfEligible(c, existing);
            return;
        }
        try (InputStream in = c.getAssets().open(ASSET_DIR + "/" + assetName)) {
            GpuDriver.Info info = GpuDriver.install(c, in, fallback);
            Prefs.of(c).edit().putString(PREF_BUNDLED, assetName).commit();
            Log.i("nxnative", "DUO: installed bundled driver " + assetName + " -> " + info.label());
            autoSelectIfEligible(c, info);
        } catch (IOException e) {
            Log.w("nxnative", "DUO: bundled driver install skipped (" + assetName + "): " + e);
        }
    }

    private static void autoSelectIfEligible(Context c, GpuDriver.Info info) {
        if (!isAdreno722(c)) return;
        if (GpuDriver.selected(c) != null) return;
        if (KnownDrivers.find(null, Prefs.facts(c, Recommend.SYSTEM), info.name, info.description, info.version) != null) {
            Log.w("nxnative", "DUO: bundled driver flagged by KnownDrivers, not auto-selecting: " + info.label());
            return;
        }
        GpuDriver.select(c, info);
        Log.i("nxnative", "DUO: auto-selected bundled driver " + info.label() + " on Adreno 722");
    }

    private static GpuDriver.Info findByFolderOrName(Context c, String fallback) {
        for (GpuDriver.Info i : GpuDriver.installed(c)) {
            if (i.dir.getName().equalsIgnoreCase(fallback) || i.name.equalsIgnoreCase(fallback)) return i;
        }
        return null;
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
