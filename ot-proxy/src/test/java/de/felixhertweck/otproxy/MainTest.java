package de.felixhertweck.otproxy;

import java.net.InetAddress;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

import de.felixhertweck.otproxy.config.ProxyConfig;
import de.felixhertweck.otproxy.core.model.RuleResult;
import de.felixhertweck.otproxy.core.model.ViolationAction;
import de.felixhertweck.otproxy.core.model.WriteRequest;
import org.junit.jupiter.api.Test;

class MainTest {

    private static final RuleResult DENIED = RuleResult.deny(ViolationAction.REJECT, "no");

    private static WriteRequest request(double value) {
        return new WriteRequest("modbus", "2", value, "10.0.0.1", Instant.now());
    }

    @Test
    void violationLogPrintsIntegralValuesWithoutFraction() {
        assertThat(Main.violationMessage(request(100), DENIED))
                .isEqualTo("VIOLATION protocol=modbus target=2 value=100 ip=10.0.0.1 reason=no");
        assertThat(Main.violationMessage(request(-3), DENIED)).contains(" value=-3 ");
        assertThat(Main.violationMessage(request(9.5), DENIED)).contains(" value=9.5 ");
    }

    @Test
    void violationLogOmitsTheValueOfValuelessRequests() {
        assertThat(Main.violationMessage(request(Double.NaN), DENIED))
                .isEqualTo("VIOLATION protocol=modbus target=2 ip=10.0.0.1 reason=no");
    }

    @Test
    void iec61850ProxyBindsToTheConfiguredListenHost() throws Exception {
        ProxyConfig config = new ProxyConfig();
        config.setProtocol("iec61850");
        config.getProxy().getListen().setHost("127.0.0.1");
        assertThat(Main.createIec61850Proxy(config, Main.createPipeline(config)).bindAddress())
                .isEqualTo(InetAddress.getByName("127.0.0.1"));
    }
}
