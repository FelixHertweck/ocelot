package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.util.HexFormat;

import com.beanit.josistack.ClientAcseSap;
import de.felixhertweck.otproxy.config.UpstreamConfig;

/**
 * OSI addressing the proxy uses when it associates with the IED. A {@code null} value keeps the
 * {@code iec61850bean} default (pSel {@code 00000001}, sSel {@code 0001}, AP titles {@code
 * 1.1.999.1.1} called / {@code 1.1.999.1} calling, AE qualifier 12). The transport selectors
 * default to local {@code 0000}, remote {@code 0001}.
 */
public record UpstreamAcseParameters(
        byte[] tselLocal,
        byte[] tselRemote,
        byte[] pselLocal,
        byte[] pselRemote,
        byte[] sselLocal,
        byte[] sselRemote,
        int[] apTitleCalled,
        int[] apTitleCalling,
        Integer aeQualifierCalled,
        Integer aeQualifierCalling) {

    private static final byte[] T_SEL_LOCAL = {0, 0};
    private static final byte[] T_SEL_REMOTE = {0, 1};

    /** The values previously hard-coded in the proxy. */
    public static UpstreamAcseParameters defaults() {
        return new UpstreamAcseParameters(
                T_SEL_LOCAL, T_SEL_REMOTE, null, null, null, null, null, null, null, null);
    }

    /**
     * Parses the optional {@code proxy.upstream} ACSE settings.
     *
     * @throws IllegalArgumentException for malformed hex selectors or AP titles
     */
    public static UpstreamAcseParameters from(UpstreamConfig c) {
        return new UpstreamAcseParameters(
                hex("tsel_local", c.getTselLocal(), T_SEL_LOCAL),
                hex("tsel_remote", c.getTselRemote(), T_SEL_REMOTE),
                hex("psel_local", c.getPselLocal(), null),
                hex("psel_remote", c.getPselRemote(), null),
                hex("ssel_local", c.getSselLocal(), null),
                hex("ssel_remote", c.getSselRemote(), null),
                oid("ap_title_called", c.getApTitleCalled()),
                oid("ap_title_calling", c.getApTitleCalling()),
                c.getAeQualifierCalled(),
                c.getAeQualifierCalling());
    }

    void applyTo(ClientAcseSap sap) {
        sap.tSap.tSelLocal = tselLocal != null ? tselLocal : T_SEL_LOCAL;
        sap.tSap.tSelRemote = tselRemote != null ? tselRemote : T_SEL_REMOTE;
        if (pselLocal != null) sap.pSelLocal = pselLocal;
        if (pselRemote != null) sap.pSelRemote = pselRemote;
        if (sselLocal != null) sap.sSelLocal = sselLocal;
        if (sselRemote != null) sap.sSelRemote = sselRemote;
        if (apTitleCalled != null) sap.setApTitleCalled(apTitleCalled);
        if (apTitleCalling != null) sap.setApTitleCalling(apTitleCalling);
        if (aeQualifierCalled != null) sap.setAeQualifierCalled(aeQualifierCalled);
        if (aeQualifierCalling != null) sap.setAeQualifierCalling(aeQualifierCalling);
    }

    private static byte[] hex(String key, String value, byte[] fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return HexFormat.of().parseHex(value.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "proxy.upstream." + key + " must be a hex string, got '" + value + "'", e);
        }
    }

    private static int[] oid(String key, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String[] parts = value.trim().split("\\.");
        int[] out = new int[parts.length];
        try {
            for (int i = 0; i < parts.length; i++) {
                out[i] = Integer.parseInt(parts[i]);
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "proxy.upstream." + key + " must be a dotted OID, got '" + value + "'", e);
        }
        return out;
    }
}
