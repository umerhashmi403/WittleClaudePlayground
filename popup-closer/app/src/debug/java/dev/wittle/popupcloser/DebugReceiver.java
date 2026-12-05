package dev.wittle.popupcloser;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Debug build only (never in the release APK). Lets the CI emulator script control the service:
 * <pre>
 *   am broadcast -n dev.wittle.popupcloser/.DebugReceiver --es cmd pause    # observe only, don't close
 *   am broadcast -n dev.wittle.popupcloser/.DebugReceiver --es cmd resume
 *   am broadcast -n dev.wittle.popupcloser/.DebugReceiver --es cmd hold --el ms 6000 --ez overlay true --ez filter false
 *   am broadcast -n dev.wittle.popupcloser/.DebugReceiver --es cmd reset   # default blocker layers
 *   am broadcast -n dev.wittle.popupcloser/.DebugReceiver --es cmd selftap --ei x 500 --ei y 900
 *   am broadcast -n dev.wittle.popupcloser/.DebugReceiver --es cmd dump --es name foo
 * </pre>
 */
public class DebugReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String cmd = intent.getStringExtra("cmd");
        PopupCloserService s = PopupCloserService.instance;
        if (s == null) {
            Log.w(DiagLog.TAG, "DEBUG " + cmd + ": service not connected");
            setResultCode(2);
            return;
        }
        switch (String.valueOf(cmd)) {
            case "pause": s.debugPaused = true; break;
            case "resume": s.debugPaused = false; break;
            case "hold":
                s.blocker().debugHold(intent.getLongExtra("ms", 6000),
                        intent.getBooleanExtra("overlay", true), intent.getBooleanExtra("filter", false));
                break;
            case "reset": s.blocker().debugReset(); break;
            case "selftap": s.debugTap(intent.getIntExtra("x", 0), intent.getIntExtra("y", 0)); break;
            case "dump": s.dumpNow(intent.getStringExtra("name") == null ? "debug" : intent.getStringExtra("name")); break;
            default:
                Log.w(DiagLog.TAG, "DEBUG unknown cmd " + cmd);
                setResultCode(1);
                return;
        }
        Log.i(DiagLog.TAG, "DEBUG ok " + cmd);
        setResultCode(0);
    }
}
