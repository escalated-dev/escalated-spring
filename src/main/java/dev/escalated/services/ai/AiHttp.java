package dev.escalated.services.ai;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Map;

/**
 * How AI assist reaches a provider: one HTTP exchange. The default is {@link JdkAiHttp}
 * ({@code java.net.http}, no redirects); a host may declare its own bean of this type, for a proxy
 * say. A timeout is a {@link java.net.http.HttpTimeoutException}.
 */
public interface AiHttp {

    /** One request. {@code body} is JSON, or null for a GET. */
    record Request(String method, URI uri, Map<String, String> headers, String body, Duration timeout) {
    }

    /** The status and body of the answer. */
    record Response(int status, String body) {

        public boolean successful() {
            return status >= 200 && status < 300;
        }
    }

    Response send(Request request) throws IOException, InterruptedException;
}
