package de.felixhertweck.otproxy.integration;

import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

import com.beanit.iec61850bean.ClientSap;
import de.felixhertweck.otproxy.protocol.iec61850.NoOpClientEventListener;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsPassthroughProxy;
import org.junit.jupiter.api.Test;

/** The transport connection the proxy opens to the IED. */
class MmsUpstreamConnectTest {

    @Test
    void proposesStandardTpduSizeAndClosesTheSocketWhenSetUpFails() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        int proxyPort;
        try (ServerSocket free = new ServerSocket(0, 1, loopback)) {
            proxyPort = free.getLocalPort();
        }
        try (ServerSocket ied = new ServerSocket(0, 1, loopback)) {
            MmsPassthroughProxy proxy =
                    new MmsPassthroughProxy(
                            proxyPort, loopback.getHostAddress(), ied.getLocalPort());
            proxy.start();
            try {
                CompletableFuture.runAsync(
                        () -> {
                            try {
                                new ClientSap()
                                        .associate(
                                                loopback,
                                                proxyPort,
                                                null,
                                                new NoOpClientEventListener());
                            } catch (Exception expected) {
                                // the fake IED refuses the connection
                            }
                        });
                ied.setSoTimeout(5000);
                try (Socket upstream = ied.accept()) {
                    upstream.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(upstream.getInputStream());
                    byte[] header = in.readNBytes(4);
                    byte[] request =
                            in.readNBytes(((header[2] & 0xff) << 8 | header[3] & 0xff) - 4);
                    // parameter C0 (TPDU size), length 1, 2^13 = 8192 octets
                    assertThat(request).containsSequence((byte) 0xC0, (byte) 1, (byte) 13);

                    upstream.getOutputStream().write(new byte[] {0, 0, 0, 0}); // not a valid answer
                    assertThat(in.read()).isEqualTo(-1);
                }
            } finally {
                proxy.stop();
            }
        }
    }
}
