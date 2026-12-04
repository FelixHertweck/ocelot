package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import com.beanit.josistack.AcseAssociation;
import com.beanit.josistack.DecodingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One downstream client paired with exactly one upstream association. Two pump threads relay MMS
 * PDUs in each direction through an {@link MmsPduInterceptor}. When either side ends, both
 * associations are closed exactly once.
 */
final class MmsSession {

    private static final Logger log = LoggerFactory.getLogger(MmsSession.class);

    /** Larger than any negotiable MMS PDU (client proposes 65000) plus OSI overhead. */
    private static final int PDU_BUFFER_SIZE = 131072;

    /** MMS ConcludeRequest ([11] NULL) and ConcludeResponse ([12] NULL) leading tag bytes. */
    private static final int TAG_CONCLUDE_RESPONSE = 0x8C;

    private final String id;
    private final AcseAssociation downstream;
    private final AcseAssociation upstream;
    private final MmsPduInterceptor interceptor;
    private final Consumer<MmsSession> onClosed;

    private final Object downstreamSendLock = new Object();
    private final Object upstreamSendLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private Thread downToUp;
    private Thread upToDown;

    MmsSession(
            String id,
            AcseAssociation downstream,
            AcseAssociation upstream,
            MmsPduInterceptor interceptor,
            Consumer<MmsSession> onClosed) {
        this.id = id;
        this.downstream = downstream;
        this.upstream = upstream;
        this.interceptor = interceptor;
        this.onClosed = onClosed;
    }

    void start() {
        downToUp = new Thread(this::pumpDownstream, "mms-down-to-up-" + id);
        upToDown = new Thread(this::pumpUpstream, "mms-up-to-down-" + id);
        downToUp.setDaemon(true);
        upToDown.setDaemon(true);
        downToUp.start();
        upToDown.start();
    }

    boolean isClosed() {
        return closed.get();
    }

    /** Sends towards the client. All downstream writes go through one lock. */
    void sendDownstream(byte[] pdu) throws IOException {
        synchronized (downstreamSendLock) {
            downstream.send(ByteBuffer.wrap(pdu));
        }
    }

    private void sendUpstream(byte[] pdu) throws IOException {
        synchronized (upstreamSendLock) {
            upstream.send(ByteBuffer.wrap(pdu));
        }
    }

    private void pumpDownstream() {
        try {
            ByteBuffer buffer = ByteBuffer.allocate(PDU_BUFFER_SIZE);
            while (!closed.get()) {
                byte[] pdu = receive(downstream, buffer);
                if (pdu == null) {
                    continue;
                }
                interceptor.onDownstreamPdu(pdu, this::sendUpstream, this::sendDownstream);
            }
        } catch (Exception e) {
            logEnd("downstream", e);
        } finally {
            close();
        }
    }

    private void pumpUpstream() {
        try {
            ByteBuffer buffer = ByteBuffer.allocate(PDU_BUFFER_SIZE);
            while (!closed.get()) {
                byte[] pdu = receive(upstream, buffer);
                if (pdu == null) {
                    continue;
                }
                interceptor.onUpstreamPdu(pdu, this::sendDownstream, this::sendUpstream);
                if (pdu.length > 0 && (pdu[0] & 0xFF) == TAG_CONCLUDE_RESPONSE) {
                    log.debug("Session {}: conclude response forwarded, ending session", id);
                    return;
                }
            }
        } catch (Exception e) {
            logEnd("upstream", e);
        } finally {
            close();
        }
    }

    /** Returns the next PDU, or null if nothing arrived (timeout or undecodable frame). */
    private byte[] receive(AcseAssociation assoc, ByteBuffer buffer) throws IOException {
        buffer.clear();
        try {
            return assoc.receive(buffer);
        } catch (TimeoutException e) {
            return null; // idle: keep waiting
        } catch (DecodingException e) {
            log.warn("Session {}: undecodable OSI frame ignored: {}", id, e.getMessage());
            return null;
        }
    }

    private void logEnd(String side, Exception e) {
        if (closed.get()) {
            return; // expected: the other side already tore the session down
        }
        if (e instanceof EOFException) {
            log.debug("Session {}: {} closed the connection", id, side);
        } else {
            log.warn("Session {}: {} pump ended: {}", id, side, e.toString());
        }
    }

    /** Closes both associations exactly once; idempotent and safe from any thread. */
    void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        log.info("Closing MMS session {}", id);
        disconnectQuietly(downstream);
        disconnectQuietly(upstream);
        onClosed.accept(this);
    }

    /** Waits for the pump threads to end (used by stop()). */
    void awaitTermination(long millis) {
        for (Thread t : new Thread[] {downToUp, upToDown}) {
            if (t != null && t != Thread.currentThread()) {
                try {
                    t.join(millis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private static void disconnectQuietly(AcseAssociation assoc) {
        try {
            assoc.disconnect();
        } catch (RuntimeException e) {
            try {
                assoc.close();
            } catch (RuntimeException ignored) {
                // already gone
            }
        }
    }
}
