package dev.escalated.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A JSON-RPC 2.0 error answered in place of a result: an unknown method or tool, or params the
 * method cannot use. Tool failures are not this: they are results with {@code isError}, so the
 * model can read them and try again.
 */
public class JsonRpcException extends RuntimeException {

    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;

    private final int code;
    private final transient Object data;

    public JsonRpcException(int code, String message) {
        this(code, message, null);
    }

    public JsonRpcException(int code, String message, Object data) {
        super(message);
        this.code = code;
        this.data = data;
    }

    public int code() {
        return code;
    }

    /** {@code {code, message, data?}}. */
    public Map<String, Object> toError() {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", getMessage());
        if (data != null) {
            error.put("data", data);
        }
        return error;
    }
}
