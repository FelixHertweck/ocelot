package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.IOException;

/** Destination for a raw, BER-encoded MMS PDU (one side of a proxied association). */
@FunctionalInterface
public interface MmsPduSink {

    /**
     * Sends one MMS PDU. Implementations serialise concurrent callers, so this may be called from
     * any thread.
     */
    void send(byte[] mmsPdu) throws IOException;
}
