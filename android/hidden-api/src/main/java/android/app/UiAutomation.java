package android.app;

import android.view.InputEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Compile-time subset of the platform's UiAutomation. It is a system API and therefore not part of
 * the public android.jar; tekadbd obtains an instance through reflection.
 */
public class UiAutomation {
    public AccessibilityNodeInfo getRootInActiveWindow() {
        throw new RuntimeException("Stub!");
    }

    public boolean performGlobalAction(int action) {
        throw new RuntimeException("Stub!");
    }

    public boolean injectInputEvent(InputEvent event, boolean sync) {
        throw new RuntimeException("Stub!");
    }
}
