package io.loghub.logger.contract;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.sun.net.httpserver.HttpServer;
import io.loghub.contract.LogEvent;
import io.loghub.logger.config.LogHubConfig;
import io.loghub.logger.context.LogContext;
import io.loghub.logger.converter.LogEventConverter;
import io.loghub.logger.http.LogHubHttpClient;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Validates the JSON the SDK actually puts on the wire against
 * {@code components.schemas.LogEvent} of {@code LogHub-Open/loghub/contract/openapi.json}.
 * CI downloads that file and passes it as {@code -Dcontract.openapi=<path>}.
 */
class ContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void eventsOnTheWireMatchTheServerContract() throws Exception {
        String path = System.getProperty("contract.openapi");
        if (path == null) { // local run: use the sibling monorepo checkout when there is one
            path = "../../loghub/contract/openapi.json";
            assumeTrue(new File(path).isFile(), "contract not found at " + path);
        }
        assertTrue(new File(path).isFile(), "contract not found at " + path);

        // OpenAPI 3.1 schemas are JSON Schema 2020-12; point the document root at LogEvent so
        // its $refs (#/components/schemas/SdkInfo) resolve inside the same document.
        ObjectNode openapi = (ObjectNode) MAPPER.readTree(new File(path));
        openapi.put("$ref", "#/components/schemas/LogEvent");
        JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(openapi);

        // guard: the schema really is LogEvent (a bad level must fail), not an empty schema
        assertFalse(schema.validate(MAPPER.readTree(
                "{\"environment\":\"t\",\"level\":\"FATAL\",\"message\":\"m\",\"timestamp\":\"2026-01-01T00:00:00Z\"}")).isEmpty());

        JsonNode sent = sendThroughSdk();
        assertTrue(sent.isArray() && sent.size() == 3, "expected one batch of 3 events: " + sent);
        for (JsonNode event : sent) {
            Set<ValidationMessage> errors = schema.validate(event);
            assertTrue(errors.isEmpty(), errors + " in " + event);
        }
    }

    /** Converts real Logback events (plain, with exception + MDC + context, no application) and captures the request body. */
    private static JsonNode sendThroughSdk() throws Exception {
        List<String> bodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/logs", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes()));
            byte[] out = "{\"accepted\":3,\"rejected\":[]}".getBytes();
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        try {
            LoggerContext ctx = new LoggerContext();
            ch.qos.logback.classic.Logger logger = ctx.getLogger("contract.test");

            LogHubConfig withApp = new LogHubConfig();
            withApp.setApplication("default");
            withApp.setEnvironment("test");
            LogHubConfig withoutApp = new LogHubConfig();
            withoutApp.setEnvironment("test");

            LoggingEvent plain = new LoggingEvent("fqcn", logger, Level.INFO, "hello {}", null, new Object[]{"world"});
            LoggingEvent failed = new LoggingEvent("fqcn", logger, Level.ERROR, "boom", new IllegalStateException("bad"), null);
            failed.setMDCPropertyMap(Map.of("traceId", "abc-123", "user", "42"));
            LoggingEvent debug = new LoggingEvent("fqcn", logger, Level.DEBUG, "debug", null, null);
            plain.setMDCPropertyMap(Map.of());
            debug.setMDCPropertyMap(Map.of());

            List<LogEvent> events;
            LogContext.put("orderId", 7);
            try {
                events = List.of(
                        new LogEventConverter(withApp).convert(plain),
                        new LogEventConverter(withApp).convert(failed),
                        new LogEventConverter(withoutApp).convert(debug));
            } finally {
                LogContext.clear();
            }

            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/logs";
            LogHubHttpClient client = new LogHubHttpClient(endpoint, 2000, "key");
            client.send(events);
            assertEquals(0, client.getFailedCount());
        } finally {
            server.stop(0);
        }
        assertEquals(1, bodies.size());
        return MAPPER.readTree(bodies.get(0));
    }
}
