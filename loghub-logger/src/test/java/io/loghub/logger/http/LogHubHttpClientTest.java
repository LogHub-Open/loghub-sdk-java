package io.loghub.logger.http;

import com.sun.net.httpserver.HttpServer;
import io.loghub.contract.LogEvent;
import io.loghub.contract.LogLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class LogHubHttpClientTest {

    private HttpServer server;
    private final List<String> bodies = Collections.synchronizedList(new ArrayList<>());
    private final List<String> keys = Collections.synchronizedList(new ArrayList<>());

    private String start(int status, String response) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/logs", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            keys.add(exchange.getRequestHeaders().getFirst("X-API-KEY"));
            byte[] out = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/logs";
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void sendsEventsAsOneJsonArrayWithApiKey() throws IOException {
        LogHubHttpClient client = new LogHubHttpClient(start(200, "{\"accepted\":3,\"rejected\":[]}"), 2000, "key-1");
        client.send(events(3, "hello"));

        assertEquals(1, bodies.size());
        assertTrue(bodies.get(0).startsWith("[{") && bodies.get(0).endsWith("}]"));
        assertEquals(3, bodies.get(0).split("\"message\"").length - 1);
        assertEquals("key-1", keys.get(0));
        assertEquals(0, client.getFailedCount());
    }

    @Test
    void countsRejectedEventsAsFailures() throws IOException {
        LogHubHttpClient client = new LogHubHttpClient(
                start(200, "{\"accepted\":1,\"rejected\":[{\"index\":1,\"reason\":\"x\"}]}"), 2000, "k");
        client.send(events(2, "hello"));
        assertEquals(1, client.getFailedCount());
    }

    @Test
    void countsWholeBatchOnErrorStatus() throws IOException {
        LogHubHttpClient client = new LogHubHttpClient(start(401, ""), 2000, "bad");
        client.send(events(4, "hello"));
        assertEquals(4, client.getFailedCount());
    }

    @Test
    void retriesOn5xx() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int[] calls = {0};
        server.createContext("/api/logs", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int status = ++calls[0] == 1 ? 500 : 200;
            byte[] out = "{\"accepted\":2,\"rejected\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        LogHubHttpClient client = new LogHubHttpClient(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/logs", 2000, "k");
        client.send(events(2, "hello"));
        assertEquals(2, calls[0]);
        assertEquals(0, client.getFailedCount());
    }

    @Test
    void neverThrowsWhenServerIsDown() {
        LogHubHttpClient client = new LogHubHttpClient("http://127.0.0.1:1/api/logs", 500, "k");
        assertDoesNotThrow(() -> client.send(events(2, "hello")));
        assertEquals(2, client.getFailedCount());
    }

    @Test
    void splitsBatchToStayUnderOneMegabyte() throws IOException {
        LogHubHttpClient client = new LogHubHttpClient(start(200, "{\"accepted\":0,\"rejected\":[]}"), 2000, "k");
        client.send(events(30, "x".repeat(50_000))); // ~1.5 MB in total

        assertTrue(bodies.size() >= 2);
        bodies.forEach(b -> assertTrue(b.getBytes(StandardCharsets.UTF_8).length <= 1024 * 1024));
        assertEquals(30, bodies.stream().mapToInt(b -> b.split("\"message\"").length - 1).sum());
    }

    private static List<LogEvent> events(int n, String message) {
        return IntStream.range(0, n).mapToObj(i -> LogEvent.builder()
                .application("app").environment("test").level(LogLevel.INFO)
                .message(message).timestamp(Instant.now()).build()).toList();
    }
}
