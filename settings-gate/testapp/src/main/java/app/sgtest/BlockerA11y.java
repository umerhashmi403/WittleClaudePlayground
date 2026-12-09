package app.sgtest;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;

import java.io.File;

public class BlockerA11y extends AccessibilityService {
    /** While this file exists the service crashes as soon as it connects (a blocker that's asleep). */
    static File crashFlag(android.content.Context c) {
        return new File(c.getFilesDir(), "crash_on_connect");
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        if (crashFlag(this).exists()) throw new IllegalStateException("test: not running on purpose");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }
}
