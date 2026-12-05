package top.niunaijun.blackboxa.bridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.Objects;

final class Tailnet {
    static final String VPS_ADDRESS = "100.91.211.101";
    static final String VPS_ORIGIN = "https://mitasia.in/blackbox/";

    static String vpsAddress(Context context) {
        if (context == null) return VPS_ADDRESS;
        SharedPreferences prefs = context.getSharedPreferences(EnrollmentActivity.SETTINGS, Context.MODE_PRIVATE);
        String custom = prefs.getString("tailnet_vps_address", "").trim();
        return custom.isEmpty() ? VPS_ADDRESS : custom;
    }

    static String vpsOrigin(Context context) {
        if (context == null) return VPS_ORIGIN;
        SharedPreferences prefs = context.getSharedPreferences(EnrollmentActivity.SETTINGS, Context.MODE_PRIVATE);
        String custom = prefs.getString("tailnet_vps_origin", "").trim();
        return custom.isEmpty() ? VPS_ORIGIN : custom;
    }

    final Network network;
    final InetAddress address;

    private Tailnet(Network network, InetAddress address) {
        this.network = network;
        this.address = address;
    }

    static Tailnet current(Context context) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        if (manager == null) return null;
        Network active = manager.getActiveNetwork();
        Tailnet found = inspect(manager, active);
        if (found != null) return found;
        for (Network network : manager.getAllNetworks()) {
            if (network.equals(active)) continue;
            found = inspect(manager, network);
            if (found != null) return found;
        }
        return null;
    }

    private static Tailnet inspect(ConnectivityManager manager, Network network) {
        if (network == null) return null;
        NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
        if (capabilities == null || !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null;
        LinkProperties link = manager.getLinkProperties(network);
        if (link == null) return null;
        for (LinkAddress local : link.getLinkAddresses()) {
            if (isTailnetAddress(local.getAddress())) return new Tailnet(network, local.getAddress());
        }
        return null;
    }

    String hostAddress() {
        return address.getHostAddress();
    }

    static boolean isTailnetAddress(InetAddress address) {
        if (!(address instanceof Inet4Address)) return false;
        byte[] bytes = address.getAddress();
        return bytes[0] == 100 && (bytes[1] & 0xc0) == 64;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Tailnet && network.equals(((Tailnet) other).network)
                && address.equals(((Tailnet) other).address);
    }

    @Override
    public int hashCode() {
        return Objects.hash(network, address);
    }
}
