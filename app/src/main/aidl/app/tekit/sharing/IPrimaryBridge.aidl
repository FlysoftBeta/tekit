package app.tekit.sharing;

import android.os.Bundle;
import app.tekit.sharing.ICompanionEndpoint;

interface IPrimaryBridge {
    // The saved preferences for the live session, or an empty array while unavailable.
    long[] readPreferences(@nullable String nonce);

    @nullable Bundle sync(String nonce, ICompanionEndpoint companion, boolean accessibilityConnected);

    boolean openDock(String nonce);
}
