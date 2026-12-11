package dev.escalated.services.ai;

import java.util.List;

/** A provider wire format, over {@link AiHttp} only. */
public interface AiDriver {

    /** One completion: a system prompt and one user message, no tools. */
    AiResult complete(AiEndpoint endpoint, String system, String user, int maxTokens, double temperature);

    /** The model ids the provider lists, sorted. */
    List<String> models(AiEndpoint endpoint);
}
