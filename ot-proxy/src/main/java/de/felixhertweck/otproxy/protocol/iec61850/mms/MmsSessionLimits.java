package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.time.Duration;

import de.felixhertweck.otproxy.config.ListenConfig;

/**
 * Limits that keep one client from exhausting the IED's association slots (every proxied session
 * holds its own upstream association) or the proxy's own connection slots (connections that never
 * finish the handshake).
 *
 * @param maxSessions concurrent sessions in total (at least 1)
 * @param maxSessionsPerIp concurrent sessions per downstream IP address (at least 1); peers whose
 *     address cannot be determined share the key {@code "unknown"}
 * @param idleTimeout a session without any MMS PDU in either direction for this long is closed;
 *     {@link Duration#ZERO} disables the timeout
 * @param handshakeTimeout a connection must complete the COTP and ACSE/MMS association handshake
 *     within this time (positive; the configuration accepts whole seconds from 1)
 * @param maxHandshakes concurrent connections still in the handshake (at least 1)
 * @param maxHandshakesPerIp concurrent connections still in the handshake per IP (at least 1)
 */
public record MmsSessionLimits(
        int maxSessions,
        int maxSessionsPerIp,
        Duration idleTimeout,
        Duration handshakeTimeout,
        int maxHandshakes,
        int maxHandshakesPerIp) {

    private static final ListenConfig DEFAULTS = new ListenConfig();

    public MmsSessionLimits {
        if (maxSessions < 1 || maxSessionsPerIp < 1) {
            throw new IllegalArgumentException(
                    "max_sessions and max_sessions_per_ip must be at least 1");
        }
        if (idleTimeout == null || idleTimeout.isNegative()) {
            throw new IllegalArgumentException("idle_timeout_seconds must not be negative");
        }
        // josistack takes whole milliseconds and treats 0 as "wait forever"
        if (handshakeTimeout == null
                || handshakeTimeout.isNegative()
                || handshakeTimeout.toMillis() < 1) {
            throw new IllegalArgumentException("handshake timeout must be at least 1 ms");
        }
        if (maxHandshakes < 1 || maxHandshakesPerIp < 1) {
            throw new IllegalArgumentException(
                    "max_handshakes and max_handshakes_per_ip must be at least 1");
        }
    }

    /** Session caps and idle timeout as given, handshake limits at their defaults. */
    public MmsSessionLimits(int maxSessions, int maxSessionsPerIp, Duration idleTimeout) {
        this(
                maxSessions,
                maxSessionsPerIp,
                idleTimeout,
                Duration.ofSeconds(DEFAULTS.getHandshakeTimeoutSeconds()),
                DEFAULTS.getMaxHandshakes(),
                DEFAULTS.getMaxHandshakesPerIp());
    }

    /**
     * The defaults of {@link ListenConfig}: 8 sessions, 4 per IP, no idle timeout, 10 s handshake
     * timeout, 16 handshakes, 4 per IP.
     */
    public static MmsSessionLimits defaults() {
        return from(new ListenConfig());
    }

    /**
     * Validates and converts the {@code proxy.listen} settings; a value out of range (e.g. a cap
     * below 1 or a negative idle timeout) is rejected with an {@link IllegalArgumentException}
     * rather than adjusted.
     */
    public static MmsSessionLimits from(ListenConfig listen) {
        if (listen.getIdleTimeoutSeconds() < 0) {
            throw new IllegalArgumentException(
                    "idle_timeout_seconds must not be negative (0 disables the timeout)");
        }
        if (listen.getHandshakeTimeoutSeconds() < 1) {
            throw new IllegalArgumentException("handshake_timeout_seconds must be at least 1");
        }
        return new MmsSessionLimits(
                listen.getMaxSessions(),
                listen.getMaxSessionsPerIp(),
                Duration.ofSeconds(listen.getIdleTimeoutSeconds()),
                Duration.ofSeconds(listen.getHandshakeTimeoutSeconds()),
                listen.getMaxHandshakes(),
                listen.getMaxHandshakesPerIp());
    }

    /** True if idle sessions are closed. */
    public boolean idleTimeoutEnabled() {
        return !idleTimeout.isZero();
    }

    /**
     * The transport layer's own connection cap (josistack {@code maxConnections}): established
     * sessions plus handshakes, with the handshake budget once more as slack for the short window
     * in which a closing connection is already released here but not yet in josistack. The proxy's
     * own handshake gate keeps the count below it; it is only a backstop.
     */
    public int transportConnectionCap() {
        long cap = (long) maxSessions + 2L * maxHandshakes;
        return (int) Math.min(Integer.MAX_VALUE, cap);
    }
}
