package app.tekit.sharing;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Process;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** Probes the current user's VPN from the instrumentation APK's ordinary app UID. */
public final class VpnTrafficReceiver extends BroadcastReceiver {
    private static final String ACTION = "app.tekit.test.CHECK_VPN_TRAFFIC";
    private static final int DNS_TIMEOUT_MS = 3_000;
    private static final int DNS_HEADER_SIZE = 12;
    private static final short TYPE_A = 1;
    private static final short CLASS_IN = 1;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!isOrderedBroadcast()) return;
        if (!ACTION.equals(intent.getAction()) || intent.getData() != null || intent.getExtras() != null) {
            setResult(Activity.RESULT_CANCELED, "invalid-request", null);
            return;
        }
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.P || Build.SUPPORTED_ABIS.length == 0
                || !"x86_64".equals(Build.SUPPORTED_ABIS[0])
                || !("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE))) {
            setResult(Activity.RESULT_CANCELED, "unsupported-emulator", null);
            return;
        }

        PendingResult pending = goAsync();
        try {
            new Thread(() -> {
                try {
                    checkVpn(context, pending);
                } catch (SocketTimeoutException timeout) {
                    pending.setResult(Activity.RESULT_CANCELED, "dns-timeout", null);
                } catch (IOException | RuntimeException failure) {
                    pending.setResult(Activity.RESULT_CANCELED, "probe-failed", null);
                } finally {
                    pending.finish();
                }
            }, "tekit-vpn-probe").start();
        } catch (RuntimeException failure) {
            pending.setResult(Activity.RESULT_CANCELED, "probe-start-failed", null);
            pending.finish();
        }
    }

    private static void checkVpn(Context context, PendingResult pending) throws IOException {
        ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
        Network vpn = connectivity.getActiveNetwork();
        NetworkCapabilities capabilities = vpn == null ? null : connectivity.getNetworkCapabilities(vpn);
        if (capabilities == null || !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            pending.setResult(Activity.RESULT_CANCELED, "no-active-vpn", null);
            return;
        }

        InetAddress tunAddress = InetAddress.getByAddress(new byte[] {(byte) 172, 19, 0, 1});
        InetAddress resolver = InetAddress.getByAddress(new byte[] {(byte) 172, 19, 0, 2});
        LinkProperties link = connectivity.getLinkProperties(vpn);
        String iface = link == null ? null : link.getInterfaceName();
        if (iface == null || iface.isEmpty() || !link.getDnsServers().contains(resolver)
                || link.getLinkAddresses().stream().noneMatch(address ->
                        address.getPrefixLength() == 30 && tunAddress.equals(address.getAddress()))) {
            pending.setResult(Activity.RESULT_CANCELED, "unexpected-vpn-link", null);
            return;
        }

        byte[] query = dnsQuery();
        byte[] reply = new byte[512];
        DatagramPacket packet = new DatagramPacket(reply, reply.length);
        try (DatagramSocket socket = new DatagramSocket(null)) {
            vpn.bindSocket(socket);
            socket.connect(new InetSocketAddress(resolver, 53));
            if (!tunAddress.equals(socket.getLocalAddress())) {
                pending.setResult(Activity.RESULT_CANCELED, "unexpected-source-address", null);
                return;
            }
            socket.setSoTimeout(DNS_TIMEOUT_MS);
            socket.send(new DatagramPacket(query, query.length));
            socket.receive(packet);
        }
        if (!matchesFakeIpReply(query, ByteBuffer.wrap(reply, 0, packet.getLength()))) {
            pending.setResult(Activity.RESULT_CANCELED, "unexpected-dns-reply", null);
            return;
        }

        pending.setResult(Activity.RESULT_OK, "uid=" + Process.myUid() + " iface=" + iface, null);
    }

    private static byte[] dnsQuery() {
        byte[] label = ("vpn-" + UUID.randomUUID()).getBytes(StandardCharsets.US_ASCII);
        byte[] suffix = "test".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer query = ByteBuffer.allocate(DNS_HEADER_SIZE + 1 + label.length + 1 + suffix.length + 1 + 4);
        query.putShort((short) ThreadLocalRandom.current().nextInt(0x10000));
        query.putShort((short) 0x0100); // Recursion desired.
        query.putShort((short) 1); // One question.
        query.putShort((short) 0).putShort((short) 0).putShort((short) 0);
        query.put((byte) label.length).put(label).put((byte) suffix.length).put(suffix).put((byte) 0);
        query.putShort(TYPE_A).putShort(CLASS_IN);
        return query.array();
    }

    private static boolean matchesFakeIpReply(byte[] query, ByteBuffer reply) {
        if (reply.remaining() < query.length) return false;
        if (reply.getShort() != ByteBuffer.wrap(query).getShort()) return false;
        // Require a standard, non-truncated response with a success code.
        if ((reply.getShort() & 0xfa0f) != 0x8000) return false;
        if (reply.getShort() != 1 || reply.getShort() != 1 || reply.getShort() != 0 || reply.getShort() != 0) {
            return false;
        }
        if (!matchesBytes(reply, query, DNS_HEADER_SIZE, query.length)) return false;

        // The one answer can point to the question name or spell it out.
        if (reply.remaining() < 2) return false;
        if ((reply.get(reply.position()) & 0xc0) == 0xc0) {
            if ((reply.getShort() & 0xffff) != (0xc000 | DNS_HEADER_SIZE)) return false;
        } else if (!matchesBytes(reply, query, DNS_HEADER_SIZE, query.length - 4)) {
            return false;
        }
        if (reply.remaining() != 14 || reply.getShort() != TYPE_A || reply.getShort() != CLASS_IN) return false;
        reply.getInt(); // TTL.
        return reply.getShort() == 4 && (reply.get() & 0xff) == 198 && (reply.get() & 0xfe) == 18;
    }

    private static boolean matchesBytes(ByteBuffer packet, byte[] expected, int from, int to) {
        if (packet.remaining() < to - from) return false;
        for (int index = from; index < to; index++) {
            if (packet.get() != expected[index]) return false;
        }
        return true;
    }
}
