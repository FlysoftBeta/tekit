package android.app;

import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Compile-time subset of the platform's UiAutomation. The bootstrap helper obtains its instance by
 * reflection; {@code getServiceInfo}/{@code setServiceInfo} are reflection-only and not declared
 * here.
 */
public class UiAutomation {
    public AccessibilityNodeInfo getRootInActiveWindow() {
        throw new RuntimeException("Stub!");
    }

    public boolean performGlobalAction(int action) {
        throw new RuntimeException("Stub!");
    }
}
