package app.tekit.vpn;

import android.os.ParcelFileDescriptor;

interface ICompanionVpnEndpoint {
    boolean isActive(String nonce);
    ParcelFileDescriptor take(out String[] token);
    String resolve(int protocol, in byte[] source, int sourcePort, in byte[] target, int targetPort);
}
