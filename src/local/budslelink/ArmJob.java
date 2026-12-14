package local.budslelink;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.PersistableBundle;
import android.util.Log;

import java.io.File;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps Samsung's Buds plugin working on this Intel Googlebook by switching it to ARM mode whenever Intel mode
 * does not work for the installed version.
 *
 * Before version 9.0.10.3700, Samsung's plugin shipped an incomplete x86_64 library set and crashed in Intel
 * mode with an UnsatisfiedLinkError (seen 2026-10-07). Version 9.0.10.3700 works in Intel mode (tested by hand
 * on 2026-12-14), but a later version could break it again. So Intel mode counts as broken for a version when
 * the version is older than 9.0.10.3700, or when the plugin's own crash report for that version shows an
 * UnsatisfiedLinkError (Buds.intelModeBroken).
 *
 * The job runs after every restart, when CrashWatch sees a new crash of the plugin, and as a test. Only when
 * the plugin is in Intel mode does it connect to Wireless debugging with Buds LE Link's OWN paired key. It reads
 * the plugin's crash reports, and if Intel mode is broken for the installed version, it reinstalls that same
 * version from the plugin's own installed APK files with "--abi arm64-v8a", after checking that the ARM
 * libraries in them are complete. It is the same version, so it is never a downgrade, and the plugin's data and
 * pairing are kept. No saved copy of the plugin is needed, so it works for any version.
 */
public class ArmJob extends JobService {
    static final int JOB_ID = 3;
    static final String P12_PASS = "p12pass";
    static final String PORT = "adbPort";
    // The plugin version code whose Intel mode its own crash report proved broken.
    static final String INTEL_BROKEN_VERSION = "intelBrokenVersion";
    static final String REASON_RESTART = "restart";
    static final String REASON_CRASH = "crash";
    static final String REASON_TEST = "test";
    private static final String ATTEMPTS = "armAttempts";
    private static final String EXTRA_FORCE = "force";
    private static final String EXTRA_REASON = "reason";
    private static final String ARM_ABI = "arm64-v8a";
    private static final int MAX_ATTEMPTS = 20; // about 95 minutes of retries with the linear 30 s backoff below

    static File keyFile(Context c) {
        return new File(c.getFilesDir(), "adb.p12");
    }

    static boolean provisioned(Context c) {
        return keyFile(c).exists() && State.prefs(c).contains(P12_PASS);
    }

    /** After a restart (force false), or a test (force true: switches the installed version to ARM mode). */
    static void schedule(Context context, long delayMs, boolean force) {
        schedule(context, delayMs, force, force ? REASON_TEST : REASON_RESTART);
    }

    static void schedule(Context context, long delayMs, boolean force, String reason) {
        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean(EXTRA_FORCE, force);
        extras.putString(EXTRA_REASON, reason);
        State.prefs(context).edit().putInt(ATTEMPTS, 0).apply();
        context.getSystemService(JobScheduler.class).schedule(
                new JobInfo.Builder(JOB_ID, new ComponentName(context, ArmJob.class))
                        .setMinimumLatency(delayMs)
                        .setOverrideDeadline(delayMs + 60_000)
                        .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_LINEAR)
                        .setPersisted(true)
                        .setExtras(extras)
                        .build());
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        Context ctx = getApplicationContext();
        boolean force = params.getExtras().getBoolean(EXTRA_FORCE, false);
        String reason = params.getExtras().getString(EXTRA_REASON, force ? REASON_TEST : REASON_RESTART);
        if (!force && !Buds.pluginInIntelMode(ctx)) {
            Log.i(Nudge.TAG, "plugin is in ARM mode: nothing to do");
            return false;
        }
        if (!provisioned(ctx)) {
            Log.w(Nudge.TAG, "ARM check: no adb key installed");
            Checks.refreshSetupWarning(ctx);
            return false;
        }
        new Thread(() -> {
            boolean retry;
            try {
                retry = !run(ctx, force, reason);
            } catch (Exception e) {
                Log.w(Nudge.TAG, "ARM check failed", e);
                retry = true;
            }
            int attempts = State.prefs(ctx).getInt(ATTEMPTS, 0) + 1;
            State.prefs(ctx).edit().putInt(ATTEMPTS, attempts).apply();
            if (retry && attempts >= MAX_ATTEMPTS) {
                Log.w(Nudge.TAG, "ARM check gave up after " + attempts + " attempts");
                retry = false;
            }
            Checks.refreshSetupWarning(ctx); // shows the Intel-mode warning if it is still not fixed
            jobFinished(params, retry);
        }, "arm-repair").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }

    /** True when finished (repaired, nothing to do, or nothing more can be done); false to retry later. */
    private static boolean run(Context ctx, boolean force, String reason) throws Exception {
        PackageInfo plugin = Buds.pluginInfo(ctx);
        if (plugin == null) {
            Log.w(Nudge.TAG, "ARM check: Samsung's plugin is not installed");
            return true;
        }
        AdbClient adb = AdbAccess.open(ctx);
        if (adb == null) {
            Log.w(Nudge.TAG, "ARM check: Wireless debugging not reachable yet");
            return false;
        }
        try {
            AdbAccess.ensureDumpPermission(ctx, adb);
            if (!force && !Buds.pluginNeedsArmRepair(ctx)) {
                String crash = findLibraryCrash(adb, plugin);
                if (crash == null) {
                    Log.i(Nudge.TAG, "ARM check: plugin " + plugin.versionName + " is in Intel mode, and its crash"
                            + " reports show no missing-library crash: Intel mode left alone");
                    return true;
                }
                Log.w(Nudge.TAG, "ARM check: plugin " + plugin.versionName + " crashed in Intel mode: " + crash);
                State.prefs(ctx).edit().putLong(INTEL_BROKEN_VERSION, plugin.getLongVersionCode()).apply();
                reason = REASON_CRASH;
            }
            Outcome outcome = reinstallInArmMode(adb, plugin);
            if (outcome != null) {
                Log.w(Nudge.TAG, "ARM repair: " + outcome.message);
                return !outcome.retry;
            }
        } finally {
            adb.close();
        }
        if (Buds.pluginInIntelMode(ctx)) {
            Log.w(Nudge.TAG, "ARM repair: still in Intel mode after installing");
            return false;
        }
        Log.i(Nudge.TAG, "ARM repair: plugin " + plugin.versionName + " is in ARM mode"
                + (force ? " (test run)" : ""));
        if (!force) Checks.armRepaired(ctx, REASON_CRASH.equals(reason));
        CheckJob.scheduleVerify(ctx, 10_000); // reconnect the Buds app if the Buds are connected
        return true;
    }

    /**
     * The first line of an UnsatisfiedLinkError that the plugin's own crash reports show since its current
     * install (so while it ran in its current mode), or null. Reads Android's saved crash reports (they survive
     * restarts) and the crash log. Both reads are filtered on the device and limited in time and size.
     */
    static String findLibraryCrash(AdbClient adb, PackageInfo plugin) throws Exception {
        long since = plugin.lastUpdateTime - 60_000;
        String reports = adb.exec("timeout 30 dumpsys dropbox --print data_app_crash 2>/dev/null | grep -E"
                + " '^[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9:]{8} data_app_crash|^Process: |UnsatisfiedLinkError'"
                + " | tail -n 400");
        String found = libraryCrashInReports(reports, since);
        if (found != null) return found;
        String log = adb.exec("timeout 20 logcat -d -b crash -v epoch 2>/dev/null | grep -E"
                + " 'Process: " + Buds.PLUGIN + "|UnsatisfiedLinkError' | tail -n 200");
        return libraryCrashInLog(log, since);
    }

    private static final Pattern REPORT_HEADER =
            Pattern.compile("^(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) data_app_crash");

    /** Saved crash reports: a header line with the time, then "Process: <name>", then the stack trace. */
    static String libraryCrashInReports(String text, long since) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        long time = 0;
        String process = "";
        for (String line : text.split("\n")) {
            line = line.trim();
            Matcher m = REPORT_HEADER.matcher(line);
            if (m.find()) {
                try {
                    time = format.parse(m.group(1)).getTime();
                } catch (ParseException e) {
                    time = 0;
                }
                process = "";
            } else if (line.startsWith("Process: ")) {
                process = line.substring("Process: ".length()).trim();
            } else if (line.contains("UnsatisfiedLinkError") && time >= since
                    && (process.equals(Buds.PLUGIN) || process.startsWith(Buds.PLUGIN + ":"))) {
                return shorten(line);
            }
        }
        return null;
    }

    /** The crash log in "epoch" format: "<seconds> <pid> <tid> <level> AndroidRuntime: <message>". */
    static String libraryCrashInLog(String text, long since) {
        Set<String> pluginPids = new HashSet<>();
        for (String line : text.split("\n")) {
            String[] f = line.trim().split("\\s+", 6);
            if (f.length < 6) continue;
            long time;
            try {
                time = (long) (Double.parseDouble(f[0]) * 1000);
            } catch (NumberFormatException e) {
                continue;
            }
            if (time < since) continue;
            if (f[5].contains("Process: " + Buds.PLUGIN + ",") || f[5].contains("Process: " + Buds.PLUGIN + ":")) {
                pluginPids.add(f[1]);
            } else if (f[5].contains("UnsatisfiedLinkError") && pluginPids.contains(f[1])) {
                return shorten(f[5]);
            }
        }
        return null;
    }

    private static String shorten(String s) {
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    /** Why the reinstall did not happen; retry is true when trying again later may help. */
    static final class Outcome {
        final boolean retry;
        final String message;

        Outcome(boolean retry, String message) {
            this.retry = retry;
            this.message = message;
        }
    }

    /**
     * Reinstalls the installed plugin version, from its own installed APK files, in ARM mode. Returns null when
     * the install succeeded. Never installs when the ARM libraries are missing or incomplete.
     */
    static Outcome reinstallInArmMode(AdbClient adb, PackageInfo plugin) throws Exception {
        int user = AdbAccess.userId();
        String pathOut = adb.exec("pm path --user " + user + " " + Buds.PLUGIN + " 2>&1");
        List<String> apks = new ArrayList<>();
        for (String line : pathOut.split("\n")) {
            line = line.trim();
            if (line.startsWith("package:/") && line.endsWith(".apk") && !line.contains("'")) {
                apks.add(line.substring("package:".length()));
            }
        }
        if (apks.isEmpty()) return new Outcome(true, "could not find the plugin's APK files: " + shorten(pathOut));

        // Which native libraries each processor type has, across all of the plugin's APK files.
        Map<String, Set<String>> libs = new HashMap<>();
        Pattern lib = Pattern.compile("\\slib/([^/\\s]+)/([^/\\s]+\\.so)\\s*$");
        for (String apk : apks) {
            String list = adb.exec("unzip -l '" + apk + "' 2>&1 | grep ' lib/'");
            for (String line : list.split("\n")) {
                Matcher m = lib.matcher(line);
                if (m.find()) libs.computeIfAbsent(m.group(1), k -> new HashSet<>()).add(m.group(2));
            }
        }
        Set<String> arm = libs.getOrDefault(ARM_ABI, new HashSet<>());
        if (arm.isEmpty()) {
            return new Outcome(false, "version " + plugin.versionName + " has no ARM libraries on this Googlebook,"
                    + " so it cannot run in ARM mode");
        }
        for (Map.Entry<String, Set<String>> e : libs.entrySet()) {
            if (!arm.containsAll(e.getValue())) {
                Set<String> missing = new HashSet<>(e.getValue());
                missing.removeAll(arm);
                return new Outcome(false, "version " + plugin.versionName + " has incomplete ARM libraries (missing "
                        + missing + "), so ARM mode would not work either");
            }
        }

        String created = adb.exec("pm install-create -r --abi " + ARM_ABI + " -i com.android.vending --user " + user
                + " 2>&1");
        Matcher id = Pattern.compile("\\[(\\d+)\\]").matcher(created);
        if (!created.contains("Success") || !id.find()) {
            return new Outcome(true, "could not start the install: " + shorten(created.trim()));
        }
        String session = id.group(1);
        for (String apk : apks) {
            String size = adb.exec("stat -c %s '" + apk + "'").trim();
            String name = apk.substring(apk.lastIndexOf('/') + 1);
            String written = size.matches("\\d+")
                    ? adb.exec("pm install-write -S " + size + " " + session + " '" + name + "' '" + apk + "' 2>&1")
                    : "bad size: " + size;
            if (!written.contains("Success")) {
                adb.exec("pm install-abandon " + session + " 2>&1");
                return new Outcome(true, "could not copy " + name + " into the install: " + shorten(written.trim()));
            }
        }
        String committed = adb.exec("pm install-commit " + session + " 2>&1").trim();
        Log.i(Nudge.TAG, "ARM repair: reinstalling version " + plugin.versionName + " in ARM mode said: " + committed);
        if (!committed.contains("Success")) return new Outcome(true, "the install failed: " + shorten(committed));
        return null;
    }
}
