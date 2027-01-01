package de.felixhertweck.otproxy;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import de.felixhertweck.otproxy.config.ConfigLoader;
import de.felixhertweck.otproxy.config.ProxyConfig;
import de.felixhertweck.otproxy.core.model.RuleResult;
import de.felixhertweck.otproxy.core.model.WriteRequest;
import de.felixhertweck.otproxy.core.pipeline.RequestHandler;
import de.felixhertweck.otproxy.core.pipeline.RequestPipeline;
import de.felixhertweck.otproxy.core.rules.RuleEngine;
import de.felixhertweck.otproxy.core.rules.ValueRangeRule;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsPassthroughProxy;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsRequestInspector;
import de.felixhertweck.otproxy.protocol.iec61850.mms.UpstreamAcseParameters;
import de.felixhertweck.otproxy.protocol.modbus.ModbusTcpListener;
import de.felixhertweck.otproxy.protocol.modbus.ModbusTcpUpstream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class Main {

    private static final Logger log = LoggerFactory.getLogger(Main.class);

    public static void main(String[] args) throws Exception {
        ProxyConfig config = loadConfig(args);

        RequestPipeline pipeline = createPipeline(config);

        // Protocol classifier: select the proxy stack to start.
        if ("iec61850".equalsIgnoreCase(config.getProtocol())) {
            startIec61850(config, pipeline);
        } else {
            startModbus(config, pipeline);
        }
    }

    public static RequestPipeline createPipeline(ProxyConfig config) {
        RuleEngine ruleEngine = new RuleEngine(config);

        RequestHandler violationLogger =
                (req, result) -> {
                    if (!result.allowed()) {
                        log.warn(violationMessage(req, result));
                    }
                };

        return new RequestPipeline(ruleEngine, List.of(violationLogger));
    }

    /**
     * The VIOLATION log line. Integral values are printed without a fractional part (as before
     * {@code WriteRequest.value} became a double); requests without a value (NaN, e.g. an IEC 61850
     * Select or Cancel) have no {@code value=} field.
     */
    static String violationMessage(WriteRequest req, RuleResult result) {
        StringBuilder sb =
                new StringBuilder("VIOLATION protocol=")
                        .append(req.protocol())
                        .append(" target=")
                        .append(req.target());
        if (!Double.isNaN(req.value())) {
            sb.append(" value=").append(ValueRangeRule.format(req.value()));
        }
        return sb.append(" ip=")
                .append(req.sourceIp())
                .append(" reason=")
                .append(result.reason())
                .toString();
    }

    private static void startModbus(ProxyConfig config, RequestPipeline pipeline)
            throws IOException {
        ModbusTcpUpstream upstream =
                new ModbusTcpUpstream(
                        config.getProxy().getUpstream().getHost(),
                        config.getProxy().getUpstream().getPort());

        ModbusTcpListener listener =
                new ModbusTcpListener(
                        config.getProxy().getListen().getHost(),
                        config.getProxy().getListen().getPort(),
                        pipeline,
                        upstream);

        Runtime.getRuntime().addShutdownHook(new Thread(listener::stop));
        listener.start();
    }

    /** Builds the MMS request inspector from the configuration. */
    public static MmsRequestInspector createInspector(
            ProxyConfig config, RequestPipeline pipeline) {
        return new MmsRequestInspector(
                pipeline, config.getRules(), config.getProxy().getUpstream().isForceTestFlag());
    }

    /** Builds the IEC 61850 proxy from the configuration (not yet started). */
    public static MmsPassthroughProxy createIec61850Proxy(
            ProxyConfig config, RequestPipeline pipeline) throws UnknownHostException {
        String host = config.getProxy().getListen().getHost();
        if (config.getProxy().getUpstream().isForceTestFlag()) {
            log.warn("force_test_flag is on: every forwarded control command is a test command");
        }
        return new MmsPassthroughProxy(
                host == null || host.isBlank() ? null : InetAddress.getByName(host),
                config.getProxy().getListen().getPort(),
                config.getProxy().getUpstream().getHost(),
                config.getProxy().getUpstream().getPort(),
                createInspector(config, pipeline),
                UpstreamAcseParameters.from(config.getProxy().getUpstream()),
                config.getProxy().getListen().getMaxSessions());
    }

    private static void startIec61850(ProxyConfig config, RequestPipeline pipeline)
            throws Exception {
        MmsPassthroughProxy proxy = createIec61850Proxy(config, pipeline);

        CountDownLatch latch = new CountDownLatch(1);
        Runtime.getRuntime()
                .addShutdownHook(
                        new Thread(
                                () -> {
                                    proxy.stop();
                                    latch.countDown();
                                }));
        proxy.start();

        // startListening returns immediately; block the main thread until shutdown.
        latch.await();
    }

    private static ProxyConfig loadConfig(String[] args) throws IOException {
        if (args.length > 0) {
            Path configPath = Path.of(args[0]);
            log.info("Loading config from {}", configPath.toAbsolutePath());
            return ConfigLoader.load(configPath);
        }

        // Fall back to bundled default config
        try (InputStream in = Main.class.getClassLoader().getResourceAsStream("proxy-config.yml")) {
            if (in == null)
                throw new IllegalStateException("No proxy-config.yml found on classpath");
            log.info("Loading bundled default config");
            return ConfigLoader.load(in);
        }
    }
}
