package local.budslelink;

import android.Manifest;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.util.Log;
import java.util.List;

/**
 * Notices when Samsung's plugin crashes while it runs in Intel mode, so that ArmJob can read the crash report and
 * switch the plugin to ARM mode if a missing library caused it. It reads only the plugin's crash history that
 * Android keeps for every app (no adb needed, but it needs the DUMP permission, which ArmJob and AutoConnectJob
 * grant through adb). It runs with every CheckJob run (every 15 minutes and after Buds connections) and does
 * nothing while the plugin is in ARM mode.
 */
final class CrashWatch {
    // Time of the newest plugin crash already handed to ArmJob, so each crash is checked once.
    static final String LAST_CRASH_AT = "lastPluginCrashAt";

    private CrashWatch() {}

    static void check(Context ctx) {
        try {
            if (ctx.checkSelfPermission(Manifest.permission.DUMP) != PackageManager.PERMISSION_GRANTED) return;
            if (!Buds.pluginInIntelMode(ctx)) return;
            PackageInfo plugin = Buds.pluginInfo(ctx);
            if (plugin == null) return;
            // Only crashes of the current install count: an update or a reinstall can change the mode.
            long since = Math.max(State.prefs(ctx).getLong(LAST_CRASH_AT, 0), plugin.lastUpdateTime);
            List<ApplicationExitInfo> exits = ctx.getSystemService(ActivityManager.class)
                    .getHistoricalProcessExitReasons(Buds.PLUGIN, 0, 10);
            long newest = 0;
            for (ApplicationExitInfo exit : exits) {
                int reason = exit.getReason();
                if ((reason == ApplicationExitInfo.REASON_CRASH || reason == ApplicationExitInfo.REASON_CRASH_NATIVE)
                        && exit.getTimestamp() > since) {
                    newest = Math.max(newest, exit.getTimestamp());
                }
            }
            if (newest == 0) return;
            State.prefs(ctx).edit().putLong(LAST_CRASH_AT, newest).apply();
            Log.w(Nudge.TAG, "Samsung's plugin crashed in Intel mode: checking its crash report");
            if (ArmJob.provisioned(ctx)) ArmJob.schedule(ctx, 0, false, ArmJob.REASON_CRASH);
        } catch (RuntimeException e) {
            Log.w(Nudge.TAG, "crash watch failed", e);
        }
    }
}
