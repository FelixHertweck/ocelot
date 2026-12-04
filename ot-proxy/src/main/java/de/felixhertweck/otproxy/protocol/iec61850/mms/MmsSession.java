package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import com.beanit.josistack.AcseAssociation;
import com.beanit.josistack.DecodingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One downstream client paired with exactly one upstream association. Two pump threads relay MMS
 * PDUs in each direction through an {@link MmsPduInterceptor}. When either side ends, both
 * associations are closed exactly once.
 *
 * <p>Closing never interleaves bytes with a PDU being sent and never blocks indefinitely: a
 * transport disconnect (COTP DR) is attempted only while holding that side's send lock (tryLock, so
 * an in-flight send is never waited for) and is bounded by a guard that closes the socket hard
 * after {@link #DISCONNECT_GRACE_MILLIS}; otherwise the socket is closed without a DR.
 */
final class MmsSession {

    private static final Logger log = LoggerFactory.getLogger(MmsSession.class);

    /** Larger than any negotiable MMS PDU (client proposes 65000) plus OSI overhead. */
    private static final int PDU_BUFFER_SIZE = 131072;

    /** MMS ConcludeRequest ([11] NULL) and ConcludeResponse ([12] NULL) leading tag bytes. */
    private static final int TAG_CONCLUDE_RESPONSE = 0x8C;

    /** Upper bound for sending the transport disconnect before the socket is closed hard. */
    static final long DISCONNECT_GRACE_MILLIS = 1000;

    /** Fires the hard close if a disconnect blocks (peer not reading); shared by all sessions. */
    private static final ScheduledThreadPoolExecutor CLOSE_GUARD = closeGuard();

    private final String id;
    private final String peerAddress;
    private final AcseAssociation downstream;
    private final AcseAssociation upstream;
    private final MmsPduInterceptor interceptor;
    private final Consumer<MmsSession> onClosed;

    private final ReentrantLock downstreamSendLock = new ReentrantLock();
    private final ReentrantLock upstreamSendLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile long lastActivityNanos = System.nanoTime();

    /** Guarded by {@code this}; volatile so awaitTermination() sees them without the lock. */
    private volatile Thread downToUp;

    private volatile Thread upToDown;

    MmsSession(
            String id,
            String peerAddress,
            AcseAssociation downstream,
            AcseAssociation upstream,
            MmsPduInterceptor interceptor,
            Consumer<MmsSession> onClosed) {
        this.id = id;
        this.peerAddress = peerAddress;
        this.downstream = downstream;
        this.upstream = upstream;
        this.interceptor = interceptor;
        this.onClosed = onClosed;
    }

    private static ScheduledThreadPoolExecutor closeGuard() {
        ScheduledThreadPoolExecutor executor =
                new ScheduledThreadPoolExecutor(
                        1,
                        r -> {
                            Thread t = Executors.defaultThreadFactory().newThread(r);
                            t.setName("mms-close-guard");
                            t.setDaemon(true);
                            return t;
                        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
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

    String peerAddress() {
        return peerAddress;
    }

    boolean isClosed() {
        return closed.get();
    }

    /** Nanoseconds since the last PDU was received from either side. */
    long idleNanos() {
        return System.nanoTime() - lastActivityNanos;
    }

    /** Sends towards the client. All downstream writes go through one lock. */
    void sendDownstream(byte[] pdu) throws IOException {
        send(downstream, downstreamSendLock, pdu);
    }

    private void sendUpstream(byte[] pdu) throws IOException {
        send(upstream, upstreamSendLock, pdu);
    }

    private void send(AcseAssociation assoc, ReentrantLock lock, byte[] pdu) throws IOException {
        lock.lock();
        try {
            if (closed.get()) {
                throw new IOException("session closed");
            }
            assoc.send(ByteBuffer.wrap(pdu));
        } finally {
            lock.unlock();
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

    /**
     * Returns the next PDU, or null if nothing arrived (timeout or undecodable frame). Every
     * received PDU counts as activity for the idle timeout; reports flow IED to client only, so
     * upstream traffic keeps a session alive as well.
     */
    private byte[] receive(AcseAssociation assoc, ByteBuffer buffer) throws IOException {
        buffer.clear();
        try {
            byte[] pdu = assoc.receive(buffer);
            lastActivityNanos = System.nanoTime();
            return pdu;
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
     * Closes both associations exactly once; idempotent, safe from any thread and bounded in time
     * (see class comment).
     */
    void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        log.info("Closing MMS session {}", id);
        try {
            shutdown(downstream, downstreamSendLock);
            shutdown(upstream, upstreamSendLock);
        } finally {
            onClosed.accept(this);
        }
    }

    private static void shutdown(AcseAssociation assoc, ReentrantLock sendLock) {
        if (sendLock.tryLock()) {
            try {
                // No send is in flight and none can start (closed is set): the DR cannot
                // interleave with a PDU. If the peer stopped reading, the guard closes the socket
                // so the blocked write fails and disconnect() returns.
                ScheduledFuture<?> guard =
                        CLOSE_GUARD.schedule(
                                () -> AcseSockets.closeSocket(assoc),
                                DISCONNECT_GRACE_MILLIS,
                                TimeUnit.MILLISECONDS);
                try {
                    assoc.disconnect();
                } catch (RuntimeException ignored) {
                    // fall through to the hard close
                } finally {
                    guard.cancel(false);
                }
            } finally {
                sendLock.unlock();
            }
        }
        // A send is in flight (possibly blocked on a peer that stopped reading): close the socket
        // first, which makes that write fail instead of waiting for it, then release the
        // transport's resources. Idempotent after a successful disconnect().
        AcseSockets.closeSocket(assoc);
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
