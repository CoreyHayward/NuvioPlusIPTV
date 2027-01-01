package com.nuvio.vpn.android;

import android.content.Context;

/** Diagnostic APK only. One device-local preference; never synced or put in a VPN profile. */
public final class OpenVpnBufferDiagnostics {
    private static volatile String latest = "";
    private OpenVpnBufferDiagnostics() {}
    public static boolean enabled(Context context) {
        return context.getSharedPreferences("openvpn_buffer_diagnostic", Context.MODE_PRIVATE).getBoolean("larger_buffers", false);
    }
    public static void setEnabled(Context context, boolean enabled) {
        context.getSharedPreferences("openvpn_buffer_diagnostic", Context.MODE_PRIVATE).edit().putBoolean("larger_buffers", enabled).apply();
    }
    public static String latest() { return latest; }
    static void update(String report) { latest = report == null ? "" : report; }
}
