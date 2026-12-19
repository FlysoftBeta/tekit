package app.tekit.vpn;

import android.os.ParcelFileDescriptor;

interface ICompanionVpnEndpoint {
    String authenticate(String nonce, IBinder primary);
    boolean isActive(String nonce);
    ParcelFileDescriptor take(out String[] token);
    String resolve(int protocol, in byte[] source, int sourcePort, in byte[] target, int targetPort);
}
