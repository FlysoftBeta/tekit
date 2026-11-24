package app.tekit.bootstrap;

import com.android.uiautomator.core.Configurator;
import com.android.uiautomator.core.UiDevice;
import com.android.uiautomator.core.UiObject;
import com.android.uiautomator.core.UiSelector;
import com.android.uiautomator.testrunner.UiAutomatorTestCase;

/**
 * Drives the SPRD engineering-mode screens entirely on-device. The shell command is a short fixed
 * string that references an already-pushed script; it is read back before START so a ROM that
 * reorders Accessibility text cannot silently execute a corrupted command.
 */
public class BootstrapUi extends UiAutomatorTestCase {
    private static final long PAGE_TIMEOUT_MS = 8_000;
    private static final long FIELD_TIMEOUT_MS = 8_000;
    private static final long START_TIMEOUT_MS = 8_000;
    private static final int SET_TEXT_ATTEMPTS = 3;
    private static final int CHAR_ATTEMPTS = 5;

    public void testBootstrap() throws Exception {
        Configurator.getInstance().setWaitForIdleTimeout(0);
        String command = getParams().getString("command");
        if (command == null || command.isEmpty()) {
            throw new IllegalArgumentException("missing command parameter");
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
        step("setText " + command);
        String actual = setExactText(field, command);
        if (!command.equals(actual)) {
            throw new IllegalStateException(
                "engineering mode command field mismatch: expected [" + command + "], got [" + actual + "]");
        }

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

    /**
     * Sets the field and returns the normalized text actually present. A few ROMs deliver
     * ACTION_SET_TEXT characters out of order; retry, then repair one character at a time.
     */
    private String setExactText(UiObject field, String command) throws Exception {
        for (int attempt = 0; attempt < SET_TEXT_ATTEMPTS; attempt++) {
            field.setText("");
            Thread.sleep(80);
            field.setText(command);
            Thread.sleep(150);
            String actual = readText(field);
            if (command.equals(actual)) {
                return actual;
            }
            step("setText mismatch " + (attempt + 1) + " [" + actual + "]");
        }

        field.setText("");
        Thread.sleep(80);
        for (int index = 1; index <= command.length(); index++) {
            String prefix = command.substring(0, index);
            boolean placed = false;
            for (int attempt = 0; attempt < CHAR_ATTEMPTS; attempt++) {
                field.setText(prefix);
                Thread.sleep(70);
                if (prefix.equals(readText(field))) {
                    placed = true;
                    break;
                }
            }
            if (!placed) {
                break;
            }
        }
        return readText(field);
    }

    private String readText(UiObject field) throws Exception {
        String value = field.getText();
        return value == null ? "" : value.trim();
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
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            UiObject object = new UiObject(new UiSelector().className(className).instance(0));
            if (object.waitForExists(200)) {
                return object;
            }
            Thread.sleep(100);
        }
        return null;
    }

    private void step(String message) {
        System.out.println("BootstrapUi: " + message + " " + System.currentTimeMillis());
    }
}
