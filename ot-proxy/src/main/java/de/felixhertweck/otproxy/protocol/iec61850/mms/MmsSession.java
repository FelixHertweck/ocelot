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
 * PDUs: the client's PDUs pass through an {@link MmsPduInterceptor}, the IED's are forwarded
 * unchanged. When either side ends, the session is closed exactly once.
 *
 * <p>{@link #close()} never blocks its caller: it frees the session slot and hands the transport
 * close (which can block behind a send to a peer that stopped reading) to a daemon thread. Nothing
 * is written on close.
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

    /** Both pumps send downstream; only the downstream pump sends upstream. */
    private final Object downstreamSendLock = new Object();

    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** Guarded by {@code this}; volatile so awaitTermination() sees them without the lock. */
    private volatile Thread downToUp;

    private volatile Thread upToDown;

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

    /**
     * Starts the pump threads. Does nothing if the session was already closed (e.g. by a concurrent
     * {@code stop()}), so a closed session never spawns threads.
     */
    synchronized void start() {
        if (closed.get()) {
            return;
        }
        Thread down = new Thread(this::pumpDownstream, "mms-down-to-up-" + id);
        Thread up = new Thread(this::pumpUpstream, "mms-up-to-down-" + id);
        down.setDaemon(true);
        up.setDaemon(true);
        downToUp = down;
        upToDown = up;
        down.start();
        up.start();
    }

    String id() {
        return id;
    }

    /** Sends towards the client. All downstream writes go through one lock. */
    void sendDownstream(byte[] pdu) throws IOException {
        synchronized (downstreamSendLock) {
            send(downstream, pdu);
        }
    }

    /** Only the downstream pump calls this, so no lock is needed. */
    private void sendUpstream(byte[] pdu) throws IOException {
        send(upstream, pdu);
    }

    private void send(AcseAssociation assoc, byte[] pdu) throws IOException {
        if (closed.get()) {
            throw new IOException("session closed");
        }
        assoc.send(ByteBuffer.wrap(pdu));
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
                sendDownstream(pdu);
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

    /**
     * Ends the session once; idempotent, safe from any thread and never blocking. The session slot
     * is released immediately; the transports are closed on daemon threads (see below). A side
     * whose peer stopped reading may stay open until that peer goes away.
     */
    void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        log.info("Closing MMS session {}", id);
        try {
            // Each side in its own daemon thread: closing flushes the transport's output stream,
            // which blocks behind a send stuck on a peer that stopped reading. That must neither
            // block the caller nor keep the other side (e.g. the IED's association slot) open.
            closeInBackground(upstream, "mms-close-up-" + id);
            closeInBackground(downstream, "mms-close-down-" + id);
        } finally {
            onClosed.accept(this);
        }
    }

    private static void closeInBackground(AcseAssociation assoc, String name) {
        Thread closer = new Thread(() -> closeQuietly(assoc), name);
        closer.setDaemon(true);
        closer.start();
    }

    private static void closeQuietly(AcseAssociation assoc) {
        try {
            assoc.close();
        } catch (RuntimeException ignored) {
            // already gone
        }
    }

    /** Waits for the pump threads to end (used by stop()). */
    void awaitTermination(long millis) {
        Thread down;
        Thread up;
        synchronized (this) { // a concurrent start() has either finished or will spawn nothing
            down = downToUp;
            up = upToDown;
        }
        for (Thread t : new Thread[] {down, up}) {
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
}
