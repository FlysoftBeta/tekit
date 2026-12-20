package app.tekit.sharing;

import android.os.Bundle;

interface IPrimaryBridge {
    // The saved auto-activation and VPN preferences, or an empty array while unavailable.
    long[] readPreferences();

    @nullable Bundle sync(String nonce, IBinder companion);

    boolean openDock(String nonce);
}
