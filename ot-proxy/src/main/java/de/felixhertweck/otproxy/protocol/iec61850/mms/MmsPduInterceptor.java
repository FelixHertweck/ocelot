package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.IOException;

/**
 * Single hook point through which every MMS PDU passes on its way through the proxy. Later phases
 * implement policy here: forward the PDU unchanged, drop it, or answer locally via the sink towards
 * the sender.
 *
 * <p>Calls for one direction are made sequentially from that direction's pump thread. The two
 * directions run on different threads.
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

    /**
     * A PDU arrived from the upstream IED.
     *
     * @param pdu raw BER-encoded MMSpdu
     * @param toDownstream sink towards the client
     */
    default void onUpstreamPdu(byte[] pdu, MmsPduSink toDownstream) throws IOException {
        toDownstream.send(pdu);
    }

    /**
     * Like {@link #onUpstreamPdu(byte[], MmsPduSink)} but also gives access to the sink towards the
     * IED, for interceptors that issue follow-up requests themselves. This is the method the
     * session calls; the default delegates to the two-argument variant.
     */
    default void onUpstreamPdu(byte[] pdu, MmsPduSink toDownstream, MmsPduSink toUpstream)
            throws IOException {
        onUpstreamPdu(pdu, toDownstream);
    }
}
