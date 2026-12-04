package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

import com.beanit.josistack.AcseAssociation;
import com.beanit.josistack.AcseAssociationListener;
import com.beanit.josistack.ClientAcseSap;
import com.beanit.josistack.ServerAcseSap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Session lifecycle: start after close, and bounded close when a peer stops reading. */
class MmsSessionTest {

    private final java.util.List<ServerAcseSap> servers = new java.util.ArrayList<>();
    private final java.util.List<AcseAssociation> associations = new java.util.ArrayList<>();

    @AfterEach
    void tearDown() {
        for (AcseAssociation a : associations) {
            AcseSockets.closeSocket(a);
            a.close();
        }
        servers.forEach(ServerAcseSap::stopListening);
    }

    @Test
    void startAfterCloseSpawnsNoThreads() {
        AtomicInteger closed = new AtomicInteger();
        MmsSession session =
                new MmsSession(
                        "late-start",
                        "10.0.0.1",
                        null,
                        null,
                        MmsPduInterceptor.PASS_THROUGH,
                        s -> closed.incrementAndGet());
        session.close();
        session.close(); // idempotent
        session.start();
        session.awaitTermination(100);
        assertThat(closed).hasValue(1);
        assertThat(pumpThreadsAlive("late-start")).isZero();
    }

    @Test
    void closeIsBoundedWhileASendIsBlockedOnAPeerThatStoppedReading() throws Exception {
        // client <-> [downstream | session | upstream] <-> "IED" that never reads
        AcseAssociation[] down = pair();
        AcseAssociation[] up = pair();
        AcseAssociation client = down[0];
        AcseAssociation proxyDown = down[1];
        AcseAssociation proxyUp = up[0];
        CountDownLatch closedSignal = new CountDownLatch(1);
        MmsSession session =
                new MmsSession(
                        "blocked",
                        "127.0.0.1",
                        proxyDown,
                        proxyUp,
                        MmsPduInterceptor.PASS_THROUGH,
                        s -> closedSignal.countDown());
        proxyDown.setMessageTimeout(0);
        proxyUp.setMessageTimeout(0);
        session.start();

        // Flood the session; the downstream pump ends up blocked in sendUpstream (the IED's
        // receive window and the proxy's send buffer are full) while holding the send lock.
        byte[] big = new byte[60_004];
        big[0] = 0x04; // OCTET STRING, length 60000
        big[1] = (byte) 0x82;
        big[2] = (byte) (60_000 >> 8);
        big[3] = (byte) (60_000 & 0xFF);
        Thread flooder =
                new Thread(
                        () -> {
                            try {
                                while (!Thread.currentThread().isInterrupted()) {
                                    client.send(ByteBuffer.wrap(big));
                                }
                            } catch (IOException | RuntimeException ignored) {
                                // connection closed by the test
                            }
                        },
                        "flooder");
        flooder.setDaemon(true);
        flooder.start();
        Thread.sleep(1500);

        long start = System.nanoTime();
        session.close();
        long closeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(closeMillis).isLessThan(2 * MmsSession.DISCONNECT_GRACE_MILLIS + 1000);
        assertThat(closedSignal.await(1, TimeUnit.SECONDS)).isTrue();

        session.awaitTermination(3000);
        assertThat(pumpThreadsAlive("blocked")).isZero();
        flooder.interrupt();
    }

    private static long pumpThreadsAlive(String id) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().endsWith("-" + id) && t.getName().startsWith("mms-"))
                .filter(Thread::isAlive)
                .count();
    }

    /** An associated ACSE pair over loopback: [0] client side, [1] server side. */
    private AcseAssociation[] pair() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        BlockingQueue<AcseAssociation> accepted = new LinkedBlockingQueue<>();
        ServerAcseSap server =
                new ServerAcseSap(
                        port,
                        0,
                        loopback,
                        new AcseAssociationListener() {
                            @Override
                            public void connectionIndication(
                                    AcseAssociation association, ByteBuffer psdu) {
                                try {
                                    association.accept(ByteBuffer.wrap(MmsTestPdus.identify(1)));
                                    accepted.add(association);
                                } catch (IOException e) {
                                    association.close();
                                }
                            }

                            @Override
                            public void serverStoppedListeningIndication(IOException e) {}
                        });
        server.startListening();
        servers.add(server);
        ClientAcseSap clientSap = new ClientAcseSap();
        UpstreamAcseParameters.defaults().applyTo(clientSap);
        AcseAssociation client =
                clientSap.associate(
                        loopback, port, null, -1, null, ByteBuffer.wrap(MmsTestPdus.identify(1)));
        AcseAssociation serverSide = accepted.poll(5, TimeUnit.SECONDS);
        assertThat(serverSide).isNotNull();
        associations.add(client);
        associations.add(serverSide);
        return new AcseAssociation[] {client, serverSide};
    }
}
