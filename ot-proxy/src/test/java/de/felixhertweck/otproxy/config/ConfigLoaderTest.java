package de.felixhertweck.otproxy.config;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsSessionLimits;
import org.junit.jupiter.api.Test;

class ConfigLoaderTest {

    private static final String YAML =
            """
            proxy:
              listen:
                host: 0.0.0.0
                port: 5020
              upstream:
                host: 192.168.1.10
                port: 502
            rules:
              default_action: DENY
              default_on_violation: DISCONNECT
              default_rate_limit:
                write:
                  max_requests: 1
                  per_millis: 100
                read:
                  max_requests: 25
                  per_millis: 1000
                  on_violation: SILENT_DROP
              registers:
                - address: 100
                  description: "Pump speed"
                  allow_write: true
                  value_range:
                    min: 0
                    max: 1500
                  write:
                    max_requests: 10
                    per_millis: 60000
                  read:
                    max_requests: 50
                    per_millis: 2000
                  on_violation: MODBUS_EXCEPTION
                - address: 200
                  description: "Emergency stop"
                  allow_write: false
                  on_violation: DISCONNECT
            """;

    private static final String IEC_YAML =
            """
            protocol: iec61850
            proxy:
              listen:
                host: 0.0.0.0
                port: 10102
              upstream:
                host: 192.168.1.20
                port: 102
            rules:
              default_action: DENY
              default_on_violation: REJECT
              objects:
                - reference: "RelayIEDPROT/XCBR1.Pos"
                  description: "Circuit breaker"
                  allow_write: false
                  allow_read: true
                  on_violation: REJECT
                - reference: "RelayIEDPROT/MMXU1.TotW"
                  allow_read: true
            """;

    @Test
    void defaultsProtocolToModbus() {
        assertThat(load(YAML).getProtocol()).isEqualTo("modbus");
    }

    @Test
    void parsesIec61850Protocol() {
        assertThat(load(IEC_YAML).getProtocol()).isEqualTo("iec61850");
    }

    @Test
    void parsesIecObjectRules() {
        ProxyConfig config = load(IEC_YAML);
        assertThat(config.getRules().getObjects()).hasSize(2);

        Iec61850PointRuleConfig breaker = config.getRules().getObjects().get(0);
        assertThat(breaker.getReference()).isEqualTo("RelayIEDPROT/XCBR1.Pos");
        assertThat(breaker.key()).isEqualTo("RelayIEDPROT/XCBR1.Pos");
        assertThat(breaker.isAllowWrite()).isFalse();
        assertThat(breaker.isAllowRead()).isTrue();
        assertThat(breaker.getOnViolation()).isEqualTo("REJECT");
    }

    @Test
    void parsesProxySection() {
        ProxyConfig config = load(YAML);
        assertThat(config.getProxy().getListen().getHost()).isEqualTo("0.0.0.0");
        assertThat(config.getProxy().getListen().getPort()).isEqualTo(5020);
        assertThat(config.getProxy().getUpstream().getHost()).isEqualTo("192.168.1.10");
        assertThat(config.getProxy().getUpstream().getPort()).isEqualTo(502);
    }

    @Test
    void parsesScalarDefaultActionAsBothDirections() {
        ProxyConfig config = load(YAML);
        assertThat(config.getRules().getDefaultAction().getRead()).isEqualTo("DENY");
        assertThat(config.getRules().getDefaultAction().getWrite()).isEqualTo("DENY");
        assertThat(config.getRules().getDefaultReadAction()).isEqualTo("DENY");
        assertThat(config.getRules().getDefaultWriteAction()).isEqualTo("DENY");
    }

    @Test
    void parsesDirectionalDefaultAction() {
        String yamlWithSplitDefault =
                """
                protocol: iec61850
                proxy:
                  listen:
                    host: 0.0.0.0
                    port: 10102
                  upstream:
                    host: 192.168.1.20
                    port: 102
                rules:
                  default_action:
                    read: ALLOW
                    write: DENY
                """;
        ProxyConfig config = load(yamlWithSplitDefault);
        assertThat(config.getRules().getDefaultReadAction()).isEqualTo("ALLOW");
        assertThat(config.getRules().getDefaultWriteAction()).isEqualTo("DENY");
    }

    @Test
    void normalizesDefaultActionCase() {
        ProxyConfig config = load(YAML.replace("default_action: DENY", "default_action: deny"));
        assertThat(config.getRules().getDefaultWriteAction()).isEqualTo("DENY");
    }

    @Test
    void rejectsInvalidDefaultActionScalar() {
        assertThatThrownBy(() -> load(YAML.replace("default_action: DENY", "default_action: ALOW")))
                .hasMessageContaining("ALOW");
    }

    @Test
    void rejectsInvalidDirectionalDefaultAction() {
        String yaml =
                """
                rules:
                  default_action:
                    read: ALLOW
                    write: ALOW
                """;
        assertThatThrownBy(() -> load(yaml)).hasMessageContaining("ALOW");
    }

    @Test
    void defaultActionFailsSafeToDenyWhenUnset() {
        String yamlWithoutDefaultAction =
                """
                proxy:
                  listen:
                    host: 0.0.0.0
                    port: 5020
                  upstream:
                    host: 192.168.1.10
                    port: 502
                rules:
                  registers:
                    - address: 100
                      allow_write: true
                """;
        ProxyConfig config = load(yamlWithoutDefaultAction);
        assertThat(config.getRules().getDefaultAction()).isNull();
        assertThat(config.getRules().getDefaultReadAction()).isEqualTo("DENY");
        assertThat(config.getRules().getDefaultWriteAction()).isEqualTo("DENY");
    }

    @Test
    void parsesDefaultOnViolation() {
        ProxyConfig config = load(YAML);
        assertThat(config.getRules().getDefaultOnViolation()).isEqualTo("DISCONNECT");
    }

    @Test
    void parsesRegisterList() {
        ProxyConfig config = load(YAML);
        assertThat(config.getRules().getRegisters()).hasSize(2);
    }

    @Test
    void parsesAllowWriteAndViolationAction() {
        ProxyConfig config = load(YAML);
        RegisterRuleConfig pump = config.getRules().getRegisters().get(0);
        assertThat(pump.getAddress()).isEqualTo(100);
        assertThat(pump.isAllowWrite()).isTrue();
        assertThat(pump.getOnViolation()).isEqualTo("MODBUS_EXCEPTION");

        RegisterRuleConfig eStop = config.getRules().getRegisters().get(1);
        assertThat(eStop.getAddress()).isEqualTo(200);
        assertThat(eStop.isAllowWrite()).isFalse();
        assertThat(eStop.getOnViolation()).isEqualTo("DISCONNECT");
    }

    @Test
    void parsesValueRange() {
        ProxyConfig config = load(YAML);
        ValueRangeConfig range = config.getRules().getRegisters().get(0).getValueRange();
        assertThat(range).isNotNull();
        assertThat(range.getMin()).isEqualTo(0);
        assertThat(range.getMax()).isEqualTo(1500);
    }

    @Test
    void parsesRegisterReadWriteLimits() {
        ProxyConfig config = load(YAML);
        RegisterRuleConfig pump = config.getRules().getRegisters().get(0);

        RateLimitConfig write = pump.getWrite();
        assertThat(write).isNotNull();
        assertThat(write.getMaxRequests()).isEqualTo(10);
        assertThat(write.getPerMillis()).isEqualTo(60000);

        RateLimitConfig read = pump.getRead();
        assertThat(read).isNotNull();
        assertThat(read.getMaxRequests()).isEqualTo(50);
        assertThat(read.getPerMillis()).isEqualTo(2000);
    }

    @Test
    void parsesDefaultRateLimit() {
        ProxyConfig config = load(YAML);
        DirectionalRateLimitConfig defaults = config.getRules().getDefaultRateLimit();
        assertThat(defaults).isNotNull();

        assertThat(defaults.getWrite()).isNotNull();
        assertThat(defaults.getWrite().getMaxRequests()).isEqualTo(1);
        assertThat(defaults.getWrite().getPerMillis()).isEqualTo(100);

        assertThat(defaults.getRead()).isNotNull();
        assertThat(defaults.getRead().getMaxRequests()).isEqualTo(25);
        assertThat(defaults.getRead().getPerMillis()).isEqualTo(1000);
        assertThat(defaults.getRead().getOnViolation()).isEqualTo("SILENT_DROP");
    }

    @Test
    void iecServicesDefaultToTheRestrictiveChoice() {
        Iec61850ServicesConfig services = load(IEC_YAML).getRules().getIec61850Services();
        assertThat(services.isAllowReports()).isFalse();
        assertThat(services.isAllowDynamicDatasets()).isFalse();
        assertThat(services.isAllowFiles()).isFalse();
        assertThat(services.getReadableFcs()).isNull();
        assertThat(load(YAML).getRules().getIec61850Services().isAllowFiles()).isFalse();
    }

    @Test
    void parsesIecServicesBlock() {
        ProxyConfig config =
                load(
                        """
                        protocol: iec61850
                        rules:
                          default_action: DENY
                          iec61850_services:
                            allow_reports: true
                            allow_dynamic_datasets: true
                            allow_files: true
                            readable_fcs: [ST, MX]
                        """);
        Iec61850ServicesConfig services = config.getRules().getIec61850Services();
        assertThat(services.isAllowReports()).isTrue();
        assertThat(services.isAllowDynamicDatasets()).isTrue();
        assertThat(services.isAllowFiles()).isTrue();
        assertThat(services.getReadableFcs()).containsExactly("ST", "MX");
    }

    @Test
    void upstreamAcseParametersDefaultToTheBuiltInValues() {
        UpstreamConfig upstream = load(IEC_YAML).getProxy().getUpstream();
        assertThat(upstream.getTselLocal()).isEqualTo("0000");
        assertThat(upstream.getTselRemote()).isEqualTo("0001");
        assertThat(upstream.getPselRemote()).isNull();
        assertThat(upstream.getApTitleCalled()).isNull();
        assertThat(upstream.getAeQualifierCalled()).isNull();
    }

    @Test
    void parsesUpstreamAcseParameters() {
        UpstreamConfig upstream =
                load("""
                protocol: iec61850
                proxy:
                  upstream:
                    host: 10.0.0.5
                    port: 102
                    tsel_local: 0002
                    tsel_remote: "0003"
                    psel_local: "00000002"
                    psel_remote: "00000003"
                    ssel_local: "0002"
                    ssel_remote: "0003"
                    ap_title_called: "1.1.999.2.1"
                    ap_title_calling: "1.1.999.2"
                    ae_qualifier_called: 7
                    ae_qualifier_calling: 8
                """)
                        .getProxy()
                        .getUpstream();
        assertThat(upstream.getTselLocal()).isEqualTo("0002");
        assertThat(upstream.getTselRemote()).isEqualTo("0003");
        assertThat(upstream.getPselLocal()).isEqualTo("00000002");
        assertThat(upstream.getPselRemote()).isEqualTo("00000003");
        assertThat(upstream.getSselLocal()).isEqualTo("0002");
        assertThat(upstream.getSselRemote()).isEqualTo("0003");
        assertThat(upstream.getApTitleCalled()).isEqualTo("1.1.999.2.1");
        assertThat(upstream.getApTitleCalling()).isEqualTo("1.1.999.2");
        assertThat(upstream.getAeQualifierCalled()).isEqualTo(7);
        assertThat(upstream.getAeQualifierCalling()).isEqualTo(8);
    }

    @Test
    void sessionLimitsDefaultToDocumentedValues() {
        ListenConfig listen = load(IEC_YAML).getProxy().getListen();
        assertThat(listen.getMaxSessions()).isEqualTo(8);
        assertThat(listen.getMaxSessionsPerIp()).isEqualTo(4);
        assertThat(listen.getIdleTimeoutSeconds()).isZero(); // off: quiet report subscriptions
        assertThat(listen.getHandshakeTimeoutSeconds()).isEqualTo(10);
        assertThat(listen.getMaxHandshakes()).isEqualTo(16);
        assertThat(listen.getMaxHandshakesPerIp()).isEqualTo(4);
        MmsSessionLimits limits = MmsSessionLimits.from(listen);
        assertThat(limits.idleTimeoutEnabled()).isFalse();
        assertThat(limits.handshakeTimeout()).isEqualTo(java.time.Duration.ofSeconds(10));
        assertThat(limits.transportConnectionCap()).isEqualTo(8 + 2 * 16);
    }

    @Test
    void parsesSessionLimits() {
        ListenConfig listen =
                load("""
                protocol: iec61850
                proxy:
                  listen:
                    port: 10102
                    max_sessions: 3
                    max_sessions_per_ip: 1
                    idle_timeout_seconds: 0
                    handshake_timeout_seconds: 5
                    max_handshakes: 6
                    max_handshakes_per_ip: 2
                """)
                        .getProxy()
                        .getListen();
        assertThat(listen.getMaxSessions()).isEqualTo(3);
        assertThat(listen.getMaxSessionsPerIp()).isEqualTo(1);
        assertThat(listen.getIdleTimeoutSeconds()).isZero();
        MmsSessionLimits limits = MmsSessionLimits.from(listen);
        assertThat(limits.idleTimeoutEnabled()).isFalse();
        assertThat(limits.maxSessionsPerIp()).isEqualTo(1);
        assertThat(limits.handshakeTimeout()).isEqualTo(java.time.Duration.ofSeconds(5));
        assertThat(limits.maxHandshakes()).isEqualTo(6);
        assertThat(limits.maxHandshakesPerIp()).isEqualTo(2);
    }

    @Test
    void sessionCapsBelowOneAreRejected() {
        ListenConfig listen = new ListenConfig();
        listen.setMaxSessionsPerIp(0);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> MmsSessionLimits.from(listen))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void negativeIdleTimeoutIsRejectedNotClampedToOff() {
        ListenConfig listen =
                load("""
                protocol: iec61850
                proxy:
                  listen:
                    port: 10102
                    idle_timeout_seconds: -1
                """)
                        .getProxy()
                        .getListen();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> MmsSessionLimits.from(listen))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("idle_timeout_seconds");
    }

    @Test
    void handshakeLimitsOutOfRangeAreRejected() {
        java.util.List<java.util.function.Consumer<ListenConfig>> invalid =
                java.util.List.of(
                        l -> l.setHandshakeTimeoutSeconds(0),
                        l -> l.setHandshakeTimeoutSeconds(-5),
                        l -> l.setMaxHandshakes(0),
                        l -> l.setMaxHandshakesPerIp(0));
        for (var change : invalid) {
            ListenConfig listen = new ListenConfig();
            change.accept(listen);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> MmsSessionLimits.from(listen))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void handshakeTimeoutBelowOneMillisecondIsRejected() {
        // josistack would read 0 ms as "wait forever"
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                new MmsSessionLimits(
                                        8,
                                        4,
                                        java.time.Duration.ZERO,
                                        java.time.Duration.ofNanos(500_000),
                                        16,
                                        4))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private ProxyConfig load(String yaml) {
        return ConfigLoader.load(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    }
}
