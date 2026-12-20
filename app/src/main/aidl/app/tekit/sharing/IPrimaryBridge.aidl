package app.tekit.sharing;

import android.os.Bundle;
import app.tekit.sharing.ICompanionEndpoint;

interface IPrimaryBridge {
    // The saved auto-activation and VPN preferences, or an empty array while unavailable.
    long[] readPreferences();

    @nullable Bundle sync(String nonce, ICompanionEndpoint companion);

    boolean openDock(String nonce);
}
