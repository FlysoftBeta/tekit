package app.tekit.vpn;

import android.os.Bundle;

interface IPrimaryVpnEndpoint {
    Bundle status(String nonce);
}
