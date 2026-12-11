package dev.escalated.mcp;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.escalated.models.AgentProfile;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.security.ApiTokenAuthenticationFilter;
import dev.escalated.services.ratelimit.GuestRateLimitStore;
import dev.escalated.services.ratelimit.InMemoryGuestRateLimitStore;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * The MCP endpoint (docs/mcp.md): MCP Streamable HTTP, stateless. One JSON-RPC 2.0 message per POST,
 * answered with one JSON response; no sessions and no server-sent events, so GET and DELETE answer
 * 405. {@link McpEndpointGuard} and the token have already run.
 */
@RestController
public class McpController {

    private static final Logger log = LoggerFactory.getLogger(McpController.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration WINDOW = Duration.ofMinutes(1);

    static {
        JSON.getFactory().setStreamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64).build());
    }

    private final McpServer server;
    private final McpSettings settings;
    private final AgentProfileRepository agents;
    private final GuestRateLimitStore limits;

    public McpController(McpServer server, McpSettings settings, AgentProfileRepository agents,
                         ObjectProvider<GuestRateLimitStore> limits) {
        this.server = server;
        this.settings = settings;
        this.agents = agents;
        this.limits = limits.getIfAvailable(InMemoryGuestRateLimitStore::new);
    }

    @RequestMapping(value = McpSettings.PATH, method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.DELETE})
    public ResponseEntity<?> handle(HttpServletRequest request, Authentication authentication) throws IOException {
        Long retryAfter = throttle(request, authentication);
        if (retryAfter != null) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("message", "Too Many Attempts."));
        }
        if (!"POST".equals(request.getMethod())) {
            return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header(HttpHeaders.ALLOW, "POST").build();
        }

        JsonNode message;
        try {
            byte[] body = request.getInputStream().readAllBytes();
            message = JSON.readTree(body);
            if (message == null || message.isMissingNode()) {
                throw new IOException("empty body");
            }
        } catch (IOException invalid) {
            return error(null, new JsonRpcException(JsonRpcException.PARSE_ERROR, "Parse error: the body is not valid JSON."),
                    HttpStatus.BAD_REQUEST);
        }
        if (!message.isObject() || message.isEmpty()) {
            String text = message.isArray() && !message.isEmpty()
                    ? "Batch requests are not supported: send one JSON-RPC message per request."
                    : "Invalid Request: expected a JSON-RPC 2.0 message object.";
            return error(null, new JsonRpcException(JsonRpcException.INVALID_REQUEST, text), HttpStatus.BAD_REQUEST);
        }

        boolean hasId = message.has("id");
        JsonNode id = message.get("id");
        boolean validId = id != null && (id.isTextual() || (id.isIntegralNumber() && id.canConvertToLong()));
        JsonNode echoed = validId ? id : null;
        JsonNode version = message.get("jsonrpc");
        if (version == null || !version.isTextual() || !"2.0".equals(version.asText()) || (hasId && !validId)) {
            return error(echoed, new JsonRpcException(JsonRpcException.INVALID_REQUEST,
                    "Invalid Request: expected \"jsonrpc\": \"2.0\" and a string or number id."), HttpStatus.BAD_REQUEST);
        }
        JsonNode method = message.get("method");
        if (method == null || method.isNull()) {
            // A client's response to a server request. This server sends none, so there is nothing
            // to match it to: accept and drop it.
            if (hasId && (message.has("result") || message.has("error"))) {
                return ResponseEntity.accepted().build();
            }
            return error(echoed, new JsonRpcException(JsonRpcException.INVALID_REQUEST, "Invalid Request: no method."),
                    HttpStatus.BAD_REQUEST);
        }
        if (!method.isTextual() || method.asText().isEmpty()) {
            return error(echoed, new JsonRpcException(JsonRpcException.INVALID_REQUEST,
                    "Invalid Request: method must be a string."), HttpStatus.BAD_REQUEST);
        }
        // A notification (no id): notifications/initialized, cancelled, ...
        if (!hasId) {
            return ResponseEntity.accepted().build();
        }
        String name = method.asText();
        String protocol = request.getHeader("MCP-Protocol-Version");
        if (!"initialize".equals(name) && protocol != null && !McpServer.supportsVersion(protocol)) {
            return error(id, new JsonRpcException(JsonRpcException.INVALID_REQUEST,
                    "Unsupported MCP-Protocol-Version: " + protocol + ".",
                    Map.of("supported", McpServer.PROTOCOL_VERSIONS)), HttpStatus.BAD_REQUEST);
        }
        JsonNode params = message.get("params");
        boolean emptyList = params != null && params.isArray() && params.isEmpty();
        if (params != null && !params.isNull() && !params.isObject() && !emptyList) {
            return error(id, new JsonRpcException(JsonRpcException.INVALID_PARAMS,
                    "Invalid params: params must be an object."), HttpStatus.OK);
        }

        Object result;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> values = params == null || !params.isObject()
                    ? new LinkedHashMap<>() : JSON.convertValue(params, Map.class);
            result = server.call(name, values, caller(authentication));
        } catch (JsonRpcException e) {
            return error(id, e, HttpStatus.OK);
        } catch (RuntimeException e) {
            log.error("MCP {} failed", name, e);
            return error(id, new JsonRpcException(JsonRpcException.INTERNAL_ERROR, "Internal error."), HttpStatus.OK);
        }
        ObjectNode answer = JsonNodeFactory.instance.objectNode();
        answer.put("jsonrpc", "2.0");
        answer.set("id", id);
        answer.set("result", JSON.valueToTree(result));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(write(answer));
    }

    private McpCaller caller(Authentication authentication) {
        AgentProfile agent = agents.findByEmail(authentication.getName())
                .orElseThrow(() -> new IllegalStateException("No agent profile for the MCP token"));
        return new McpCaller(authentication, agent);
    }

    /** Requests per minute for each token, as escalated.mcp.requests-per-minute sets. */
    private Long throttle(HttpServletRequest request, Authentication authentication) {
        Object token = request.getAttribute(ApiTokenAuthenticationFilter.TOKEN_ID_ATTRIBUTE);
        String key = "escalated:mcp:" + (token != null ? "token:" + token : "user:" + authentication.getName());
        int max = Math.max(1, settings.config().getRequestsPerMinute());
        GuestRateLimitStore.Hit hit = limits.increment(key, WINDOW);
        if (hit.count() > max) {
            return Math.max(1, (hit.resetsIn().toMillis() + 999) / 1000);
        }
        return null;
    }

    private static ResponseEntity<String> error(JsonNode id, JsonRpcException e, HttpStatus status) {
        ObjectNode answer = JsonNodeFactory.instance.objectNode();
        answer.put("jsonrpc", "2.0");
        answer.set("id", id == null ? JsonNodeFactory.instance.nullNode() : id);
        answer.set("error", JSON.valueToTree(e.toError()));
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(write(answer));
    }

    /** Written here, so the answer is exactly this JSON whichever converters the host has. */
    private static String write(JsonNode answer) {
        try {
            return JSON.writeValueAsString(answer);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
