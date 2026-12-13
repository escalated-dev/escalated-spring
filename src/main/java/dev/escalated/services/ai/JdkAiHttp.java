package dev.escalated.services.ai;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow.Subscription;

/**
 * {@link AiHttp} over the JDK's {@link HttpClient}: 10 seconds to connect, the request's own
 * timeout for the answer, and redirects never followed, so an answer cannot send the key on to
 * another server.
 */
public class JdkAiHttp implements AiHttp {

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    int responseByteLimit() {
        return 8 * 1024 * 1024;
    }

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Override
    public Response send(Request request) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(request.uri())
                .timeout(request.timeout())
                .header("Accept", "application/json");
        request.headers().forEach(builder::header);
        if (request.body() == null) {
            builder.GET();
        } else {
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(request.body(), StandardCharsets.UTF_8));
        }
        HttpResponse<String> response = client.send(builder.build(), info -> new LimitedBody(responseByteLimit()));
        return new Response(response.statusCode(), response.body());
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<String> {
        private final HttpResponse.BodySubscriber<String> delegate = HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
        private int remaining;
        private Subscription subscription;

        LimitedBody(int limit) {
            remaining = limit;
        }

        @Override
        public CompletionStage<String> getBody() {
            return delegate.getBody();
        }

        @Override
        public void onSubscribe(Subscription subscription) {
            this.subscription = subscription;
            delegate.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > remaining) {
                    subscription.cancel();
                    delegate.onError(new IOException("The provider response exceeded the size limit."));
                    return;
                }
                remaining -= buffer.remaining();
            }
            delegate.onNext(buffers);
        }

        @Override
        public void onError(Throwable cause) {
            delegate.onError(cause);
        }

        @Override
        public void onComplete() {
            delegate.onComplete();
        }
    }
}
