package app.tekit.sharing;

import android.os.ParcelFileDescriptor;

interface ICompanionEndpoint {
    boolean isActive(String nonce);
    ParcelFileDescriptor take(out String[] token);
    String resolve(String token, int protocol, in byte[] source, int sourcePort, in byte[] target, int targetPort);
}
