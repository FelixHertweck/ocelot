package de.felixhertweck.otproxy.config;

public class ListenConfig {
    private String host = "0.0.0.0";
    private int port = 5020;

    // IEC 61850 only: every proxied client gets its own association to the IED, whose association
    // slots are scarce. Over-cap clients are refused before an upstream association is opened.
    private int maxSessions = 8;
    private int maxSessionsPerIp = 4;
    private int idleTimeoutSeconds = 0;

    // IEC 61850 only: connections that have not completed the COTP/ACSE handshake yet.
    private int handshakeTimeoutSeconds = 10;
    private int maxHandshakes = 16;
    private int maxHandshakesPerIp = 4;

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    /** IEC 61850: maximum concurrent proxied sessions (default 8, must be at least 1). */
    public int getMaxSessions() {
        return maxSessions;
    }

    public void setMaxSessions(int maxSessions) {
        this.maxSessions = maxSessions;
    }

    /**
     * IEC 61850: maximum concurrent proxied sessions per client IP address (default 4, must be at
     * least 1).
     */
    public int getMaxSessionsPerIp() {
        return maxSessionsPerIp;
    }

    public void setMaxSessionsPerIp(int maxSessionsPerIp) {
        this.maxSessionsPerIp = maxSessionsPerIp;
    }

    /**
     * IEC 61850: a session without any MMS PDU in either direction for this many seconds is closed
     * (default 0 = off; must not be negative). Only enable it if every client polls or has its
     * reports configured with an integrity period below the timeout: a client that only waits for
     * change-triggered reports is otherwise disconnected while the process is quiet.
     */
    public int getIdleTimeoutSeconds() {
        return idleTimeoutSeconds;
    }

    public void setIdleTimeoutSeconds(int idleTimeoutSeconds) {
        this.idleTimeoutSeconds = idleTimeoutSeconds;
    }

    /**
     * IEC 61850: a connection must complete the transport and ACSE/MMS association handshake within
     * this many seconds, else it is closed (default 10, must be at least 1).
     */
    public int getHandshakeTimeoutSeconds() {
        return handshakeTimeoutSeconds;
    }

    public void setHandshakeTimeoutSeconds(int handshakeTimeoutSeconds) {
        this.handshakeTimeoutSeconds = handshakeTimeoutSeconds;
    }

    /**
     * IEC 61850: maximum concurrent connections that are still in the handshake (default 16, must
     * be at least 1); further connections are closed right after accept.
     */
    public int getMaxHandshakes() {
        return maxHandshakes;
    }

    public void setMaxHandshakes(int maxHandshakes) {
        this.maxHandshakes = maxHandshakes;
    }

    /**
     * IEC 61850: maximum concurrent connections in the handshake per client IP address (default 4,
     * must be at least 1).
     */
    public int getMaxHandshakesPerIp() {
        return maxHandshakesPerIp;
    }

    public void setMaxHandshakesPerIp(int maxHandshakesPerIp) {
        this.maxHandshakesPerIp = maxHandshakesPerIp;
    }
}
