package dev.escalated.services.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A provider on a local port for the AI assist tests: it records every request and answers with
 * the responses queued on it, in order (a 500 when none is left). No request leaves the machine.
 */
public final class FakeAiProvider implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** One request as the provider received it; header names lower-cased. */
    public record Recorded(String method, String path, Map<String, String> headers, String body) {

        public JsonNode json() {
            try {
                return JSON.readTree(body);
            } catch (IOException notJson) {
                throw new IllegalStateException(notJson);
            }
        }

        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    private record Answer(int status, String body, long delayMillis) {
    }

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Deque<Answer> answers = new ArrayDeque<>();
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();

    private FakeAiProvider() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try (InputStream in = exchange.getRequestBody()) {
                Map<String, String> headers = new TreeMap<>();
                exchange.getRequestHeaders().forEach((name, values) ->
                        headers.put(name.toLowerCase(Locale.ROOT), String.join(",", values)));
                String query = exchange.getRequestURI().getRawQuery();
                requests.add(new Recorded(exchange.getRequestMethod(),
                        exchange.getRequestURI().getRawPath() + (query == null ? "" : "?" + query),
                        headers, new String(in.readAllBytes(), StandardCharsets.UTF_8)));
            }
            Answer answer;
            synchronized (answers) {
                answer = answers.isEmpty() ? new Answer(500, "{\"error\":\"no answer queued\"}", 0) : answers.poll();
            }
            if (answer.delayMillis() > 0) {
                try {
                    Thread.sleep(answer.delayMillis());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] bytes = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            try {
                exchange.sendResponseHeaders(answer.status(), bytes.length == 0 ? -1 : bytes.length);
                if (bytes.length > 0) {
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(bytes);
                    }
                }
            } catch (IOException clientGone) {
                // The client stopped waiting (a timeout test).
            } finally {
                exchange.close();
            }
        });
        server.setExecutor(executor);
        server.start();
    }

    public static FakeAiProvider start() {
        try {
            return new FakeAiProvider();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code http://127.0.0.1:<port>} plus {@code path}. */
    public String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    public FakeAiProvider respond(int status, String body) {
        synchronized (answers) {
            answers.add(new Answer(status, body, 0));
        }
        return this;
    }

    public FakeAiProvider respondLate(long delayMillis, int status, String body) {
        synchronized (answers) {
            answers.add(new Answer(status, body, delayMillis));
        }
        return this;
    }

    /** A Chat Completions answer. */
    public FakeAiProvider chat(String text) {
        return respond(200, chatBody(text));
    }

    /** A Messages API answer. */
    public FakeAiProvider message(String text) {
        try {
            return respond(200, JSON.writeValueAsString(Map.of(
                    "model", "claude-test",
                    "content", List.of(Map.of("type", "text", "text", text)),
                    "stop_reason", "end_turn",
                    "usage", Map.of("input_tokens", 11, "output_tokens", 5))));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String chatBody(String text) {
        try {
            return JSON.writeValueAsString(Map.of(
                    "model", "gpt-test",
                    "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", text),
                            "finish_reason", "stop")),
                    "usage", Map.of("prompt_tokens", 120, "completion_tokens", 30)));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public List<Recorded> requests() {
        return List.copyOf(requests);
    }

    public Recorded last() {
        if (requests.isEmpty()) {
            throw new AssertionError("The provider received no request");
        }
        return requests.get(requests.size() - 1);
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
