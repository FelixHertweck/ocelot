package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.time.Duration;

import de.felixhertweck.otproxy.config.ListenConfig;

/**
 * Limits that keep one client from exhausting the IED's association slots: every proxied session
 * holds its own upstream association.
 *
 * @param maxSessions concurrent sessions in total (at least 1)
 * @param maxSessionsPerIp concurrent sessions per downstream IP address (at least 1); peers whose
 *     address cannot be determined share the key {@code "unknown"}
 * @param idleTimeout a session without any MMS PDU in either direction for this long is closed;
 *     {@link Duration#ZERO} disables the timeout
 */
public record MmsSessionLimits(int maxSessions, int maxSessionsPerIp, Duration idleTimeout) {

    public MmsSessionLimits {
        if (maxSessions < 1 || maxSessionsPerIp < 1) {
            throw new IllegalArgumentException(
                    "max_sessions and max_sessions_per_ip must be at least 1");
        }
        if (idleTimeout == null || idleTimeout.isNegative()) {
            throw new IllegalArgumentException("idle timeout must not be negative");
        }
    }

    /** The defaults of {@link ListenConfig}: 8 sessions, 4 per IP, 600 s idle timeout. */
    public static MmsSessionLimits defaults() {
        return from(new ListenConfig());
    }

    public static MmsSessionLimits from(ListenConfig listen) {
        return new MmsSessionLimits(
                listen.getMaxSessions(),
                listen.getMaxSessionsPerIp(),
                Duration.ofSeconds(Math.max(0, listen.getIdleTimeoutSeconds())));
    }

    /** True if idle sessions are closed. */
    public boolean idleTimeoutEnabled() {
        return !idleTimeout.isZero();
    }
}
