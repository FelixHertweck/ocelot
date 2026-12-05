package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.IOException;

/**
 * Hook through which every PDU from the client passes on its way to the IED: forward it unchanged,
 * drop it, or answer locally via the sink towards the client. PDUs from the IED are always
 * forwarded unchanged and do not pass through here.
 *
 * <p>Calls are made sequentially from the session's downstream pump thread.
 */
public interface MmsPduInterceptor {

    /** Forwards everything unchanged. */
    MmsPduInterceptor PASS_THROUGH = new MmsPduInterceptor() {};

    /**
     * Returns the interceptor to use for one session. Called once per accepted association with the
     * downstream peer's IP address (or {@code "unknown"} if it cannot be determined); stateless
     * interceptors return themselves.
     */
    default MmsPduInterceptor forSession(String peerAddress) {
        return this;
    }

    /**
     * A PDU arrived from the downstream client.
     *
     * @param pdu raw BER-encoded MMSpdu
     * @param toUpstream sink towards the IED
     * @param toDownstream sink towards the client (for locally generated responses)
     */
    default void onDownstreamPdu(byte[] pdu, MmsPduSink toUpstream, MmsPduSink toDownstream)
            throws IOException {
        toUpstream.send(pdu);
    }
}
