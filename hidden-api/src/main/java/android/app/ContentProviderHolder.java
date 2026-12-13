package android.app;

import android.content.IContentProvider;
import android.content.pm.ProviderInfo;

/** Compile-time subset of the device's ContentProviderHolder. */
public class ContentProviderHolder {
    public final ProviderInfo info = null;
    public IContentProvider provider;

    private ContentProviderHolder() {
        throw new RuntimeException("Stub!");
    }
}
