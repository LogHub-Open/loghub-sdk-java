package io.loghub.logger.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.loghub.contract.LogEvent;
import io.loghub.logger.config.LogHubConfig;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HTTP client for sending log events to the LogHub API.
 * Uses Java's native HttpClient; called from the queue's sender thread.
 */
public class LogHubHttpClient {

    private static final String CONTENT_TYPE_JSON = "application/json";

    /** Server limit for events per request. */
    public static final int MAX_BATCH_EVENTS = 1000;
    /** Server limit is 1 MB per request; keep a margin for multi-byte characters. */
    static final int MAX_BATCH_BYTES = 900 * 1024;
    /** Backoff between retries of a 5xx or network error. */
    private static final long[] RETRY_DELAYS_MS = {500, 2000};

    private final HttpClient httpClient;
    private final ExecutorService executorService;
    private final ObjectMapper objectMapper;
    private final String endpoint;
    private final String apiKey;
    private final Duration timeout;
    private final AtomicLong failedCount = new AtomicLong();

    /**
     * Creates a new HTTP client.
     *
     * @param endpoint  the LogHub API endpoint URL
     * @param timeoutMs the request timeout in milliseconds
     */
    public LogHubHttpClient(String endpoint, int timeoutMs) {
        this(endpoint, timeoutMs, null);
    }

    /**
     * Creates a new HTTP client with API Key authentication.
     *
     * @param endpoint  the LogHub API endpoint URL
     * @param timeoutMs the request timeout in milliseconds
     * @param apiKey    the API key for authentication (can be null)
     */
    public LogHubHttpClient(String endpoint, int timeoutMs, String apiKey) {
        this.endpoint = endpoint;
        this.timeout = Duration.ofMillis(timeoutMs);
        this.apiKey = apiKey;

        // Dedicated executor so response handling never competes with the host
        // application for ForkJoinPool.commonPool(), which HttpClient uses by default.
        ThreadFactory threadFactory = r -> {
            Thread thread = new Thread(r, "loghub-http-client");
            thread.setDaemon(true);
            return thread;
        };
        this.executorService = Executors.newFixedThreadPool(2, threadFactory);

        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .executor(executorService)
                .build();

        this.objectMapper = new ObjectMapper();
        this.objectMapper.registerModule(new JavaTimeModule());
        this.objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    /**
     * Sends a batch of events as one JSON array per request ({@code POST /api/logs}).
     * Blocks the calling (sender) thread until the response arrives; never throws.
     * The batch is split so no request exceeds {@link #MAX_BATCH_BYTES}. Events the
     * server rejects ({@code rejected[]}) and failed requests count as failures.
     *
     * @param events the events to send, at most {@link #MAX_BATCH_EVENTS}
     */
    public void send(List<LogEvent> events) {
        StringBuilder body = new StringBuilder("[");
        int count = 0;
        for (LogEvent event : events) {
            String json;
            try {
                json = objectMapper.writeValueAsString(event);
            } catch (JsonProcessingException | RuntimeException e) {
                failedCount.incrementAndGet();
                continue;
            }
            if (json.length() + 2 > MAX_BATCH_BYTES) { // a single event that never fits
                failedCount.incrementAndGet();
                continue;
            }
            // ponytail: char count as byte estimate; JSON from Jackson is mostly ASCII, the margin covers the rest
            if (count > 0 && body.length() + json.length() + 2 > MAX_BATCH_BYTES) {
                post(body.append(']').toString(), count);
                body.setLength(1);
                count = 0;
            }
            if (count > 0) {
                body.append(',');
            }
            body.append(json);
            count++;
        }
        if (count > 0) {
            post(body.append(']').toString(), count);
        }
    }

    private void post(String json, int count) {
        // 5xx (e.g. SQLITE_BUSY on the server) is transient: retry with a short backoff.
        for (int attempt = 0; ; attempt++) {
            int status = postOnce(json, count);
            if (status < 500 || attempt >= RETRY_DELAYS_MS.length) {
                if (status >= 300) {
                    failedCount.addAndGet(count);
                }
                return;
            }
            try {
                Thread.sleep(RETRY_DELAYS_MS[attempt]);
            } catch (InterruptedException e) {
                failedCount.addAndGet(count);
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Returns the HTTP status (rejected items already counted), or 599 on network error. */
    private int postOnce(String json, int count) {
        try {
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(timeout)
                    .header("Content-Type", CONTENT_TYPE_JSON);
            if (apiKey != null && !apiKey.isBlank()) {
                requestBuilder.header(LogHubConfig.API_KEY_HEADER, apiKey);
            }
            HttpResponse<String> response = httpClient.send(
                    requestBuilder.POST(HttpRequest.BodyPublishers.ofString(json)).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 300) {
                // 200 {accepted, rejected[{index, reason}]}: count per-event rejections
                failedCount.addAndGet(objectMapper.readTree(response.body()).path("rejected").size());
            }
            return response.statusCode();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 499; // not retried
        } catch (Exception e) {
            // Never throw - we never want to impact the application
            return 599;
        }
    }

    /**
     * Gets the total number of send attempts that failed (network error,
     * timeout, serialization error, or a non-2xx HTTP response) since this
     * client was created.
     *
     * @return the failed send count
     */
    public long getFailedCount() {
        return failedCount.get();
    }

    /**
     * Closes the HTTP client and releases resources.
     */
    public void close() {
        executorService.shutdown();
    }
}

