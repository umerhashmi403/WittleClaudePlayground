package dev.antipin.menu;

import android.app.Application;
import android.os.Build;
import android.os.Process;

/** Starts diagnostics logging as soon as the app's process starts, for any reason. */
public final class GuardApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        Diag.init(this);
        Diag.log("process", "started, pid " + Process.myPid()
                + (Build.VERSION.SDK_INT >= 28 ? ", " + getProcessName() : "")
                + ", version " + BuildConfigVersion.name(this));
    }
}
