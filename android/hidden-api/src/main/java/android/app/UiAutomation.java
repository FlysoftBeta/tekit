package android.app;

import android.content.Context;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Compile-time subset of the platform's UiAutomation. It is a system API and therefore not part of
 * the public android.jar; tekadbd obtains an instance through reflection.
 */
public class UiAutomation {
    public UiAutomation(Context context, int flags) {
        throw new RuntimeException("Stub!");
    }

    public void connect() {
        throw new RuntimeException("Stub!");
    }

    public void connect(int flags) {
        throw new RuntimeException("Stub!");
    }

    public void disconnect() {
        throw new RuntimeException("Stub!");
    }

    public AccessibilityNodeInfo getRootInActiveWindow() {
        throw new RuntimeException("Stub!");
    }

    public boolean performGlobalAction(int action) {
        throw new RuntimeException("Stub!");
    }
}
