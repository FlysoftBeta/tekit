package app.tekit.bootstrap;

import com.android.uiautomator.core.Configurator;
import com.android.uiautomator.core.UiDevice;
import com.android.uiautomator.core.UiObject;
import com.android.uiautomator.core.UiSelector;
import com.android.uiautomator.testrunner.UiAutomatorTestCase;

/**
 * Drives the SPRD engineering-mode screens entirely on-device. It is executed with
 * `uiautomator runtest` so button waits and text injection use Accessibility directly instead of
 * repeated `uiautomator dump` round trips from the installer host.
 */
public class BootstrapUi extends UiAutomatorTestCase {
    private static final long PAGE_TIMEOUT_MS = 8_000;
    private static final long FIELD_TIMEOUT_MS = 8_000;
    private static final long START_TIMEOUT_MS = 8_000;

    public void testBootstrap() throws Exception {
        Configurator.getInstance().setWaitForIdleTimeout(0);
        String script = getParams().getString("script");
        if (script == null || script.isEmpty()) {
            throw new IllegalArgumentException("missing script parameter");
        }

        step("start");
        UiDevice device = getUiDevice();
        if (!openShellPage(device)) {
            throw new IllegalStateException("engineering mode shell page did not appear");
        }

        UiObject field = findByClass(device, "android.widget.EditText", FIELD_TIMEOUT_MS);
        if (field == null) {
            throw new IllegalStateException("engineering mode command field did not appear");
        }
        step("setText");
        field.setText(script);

        step("find START");
        UiObject start = findByText(device, "START", START_TIMEOUT_MS);
        if (start == null) {
            throw new IllegalStateException("engineering mode START button did not appear");
        }
        start.click();
        step("START clicked");
        Thread.sleep(300);
        device.pressHome();
        step("home");
    }

    private boolean openShellPage(UiDevice device) throws Exception {
        UiObject field = findByClass(device, "android.widget.EditText", 500);
        if (field != null) {
            step("already on shell page");
            return true;
        }

        UiObject adbShell = findByText(device, "Adb Shell", 500);
        if (adbShell != null) {
            step("click Adb Shell");
            adbShell.click();
            return findByClass(device, "android.widget.EditText", FIELD_TIMEOUT_MS) != null;
        }

        UiObject debug = findByText(device, "DEBUG", 3_000);
        if (debug != null) {
            step("click DEBUG");
            debug.click();
            adbShell = findByText(device, "Adb Shell", PAGE_TIMEOUT_MS);
            if (adbShell != null) {
                step("click Adb Shell");
                adbShell.click();
            }
            return findByClass(device, "android.widget.EditText", FIELD_TIMEOUT_MS) != null;
        }

        for (int attempt = 0; attempt < 3; attempt++) {
            step("press back");
            device.pressBack();
            Thread.sleep(300);
            debug = findByText(device, "DEBUG", 1_000);
            if (debug != null) {
                step("click DEBUG");
                debug.click();
                adbShell = findByText(device, "Adb Shell", PAGE_TIMEOUT_MS);
                if (adbShell != null) {
                    step("click Adb Shell");
                    adbShell.click();
                }
                return findByClass(device, "android.widget.EditText", FIELD_TIMEOUT_MS) != null;
            }
        }
        return false;
    }

    private UiObject findByText(UiDevice device, String text, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            UiObject object = new UiObject(new UiSelector().textContains(text));
            if (object.waitForExists(200)) {
                return object;
            }
            object = new UiObject(new UiSelector().descriptionContains(text));
            if (object.waitForExists(200)) {
                return object;
            }
            Thread.sleep(100);
        }
        return null;
    }

    private UiObject findByClass(UiDevice device, String className, long timeoutMs) throws Exception {
        UiObject object = new UiObject(new UiSelector().className(className).instance(0));
        return object.waitForExists(timeoutMs) ? object : null;
    }

    private void step(String message) {
        System.out.println("BootstrapUi: " + message + " " + System.currentTimeMillis());
    }
}
