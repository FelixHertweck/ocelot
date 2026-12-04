package de.felixhertweck.otproxy.config;

public class ListenConfig {
    private String host = "0.0.0.0";
    private int port = 5020;

    // IEC 61850 only: every proxied client gets its own association to the IED, whose association
    // slots are scarce. Over-cap clients are refused before an upstream association is opened.
    private int maxSessions = 8;
    private int maxSessionsPerIp = 4;
    private int idleTimeoutSeconds = 600;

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
     * (default 600; 0 disables the timeout).
     */
    public int getIdleTimeoutSeconds() {
        return idleTimeoutSeconds;
    }

    public void setIdleTimeoutSeconds(int idleTimeoutSeconds) {
        this.idleTimeoutSeconds = idleTimeoutSeconds;
    }
}
