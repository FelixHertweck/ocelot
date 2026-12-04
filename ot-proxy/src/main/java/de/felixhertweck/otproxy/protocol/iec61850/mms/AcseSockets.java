package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.Socket;
import java.util.Optional;

import com.beanit.josistack.AcseAssociation;

/**
 * Access to the TCP socket below an {@code AcseAssociation}, which exposes neither its transport
 * connection nor the socket: the private {@code tConnection} / {@code socket} fields of the
 * (pinned) iec61850bean 1.9.0 are read reflectively.
 */
final class AcseSockets {

    private AcseSockets() {}

    /** The socket of the association, empty if it cannot be determined. */
    static Optional<Socket> socket(AcseAssociation association) {
        try {
            Field tConnectionField = AcseAssociation.class.getDeclaredField("tConnection");
            tConnectionField.setAccessible(true);
            Object tConnection = tConnectionField.get(association);
            if (tConnection == null) {
                return Optional.empty();
            }
            Field socketField = tConnection.getClass().getDeclaredField("socket");
            socketField.setAccessible(true);
            return Optional.ofNullable((Socket) socketField.get(tConnection));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * Closes the raw socket without writing anything. Unblocks threads blocked reading from or
     * writing to it; never blocks itself. Returns false if the socket could not be reached.
     */
    static boolean closeSocket(AcseAssociation association) {
        Optional<Socket> socket = socket(association);
        if (socket.isEmpty()) {
            return false;
        }
        try {
            socket.get().close();
        } catch (IOException ignored) {
            // closed anyway
        }
        return true;
    }
}
