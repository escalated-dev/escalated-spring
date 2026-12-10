package dev.escalated.models;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

/**
 * One AI assist request, for the admin usage table (docs/ai-assist.md). {@code prompt} and
 * {@code response} are filled only while {@code ai_log_content} is on, sealed like connection
 * keys. Ids only, no foreign keys: a row outlives the ticket, the connection and the agent.
 */
@Entity
@Table(name = "escalated_ai_requests")
public class AiRequest extends BaseEntity {

    public static final String STATUS_SUCCESS = "success";
    public static final String STATUS_ERROR = "error";

    @Column(name = "agent_id")
    private Long agentId;

    @Column(name = "ticket_id")
    private Long ticketId;

    @Column(name = "ai_connection_id")
    private Long connectionId;

    @Column(nullable = false, length = 32)
    private String feature;

    @Column(length = 200)
    private String model;

    @Column(name = "input_tokens")
    private Integer inputTokens;

    @Column(name = "output_tokens")
    private Integer outputTokens;

    @Column(name = "duration_ms")
    private Integer durationMs;

    @Column(nullable = false, length = 16)
    private String status;

    @Column(length = 500)
    private String error;

    @JsonIgnore
    @Column(columnDefinition = "TEXT")
    private String prompt;

    @JsonIgnore
    @Column(columnDefinition = "TEXT")
    private String response;

    public Long getAgentId() {
        return agentId;
    }

    public void setAgentId(Long agentId) {
        this.agentId = agentId;
    }

    public Long getTicketId() {
        return ticketId;
    }

    public void setTicketId(Long ticketId) {
        this.ticketId = ticketId;
    }

    public Long getConnectionId() {
        return connectionId;
    }

    public void setConnectionId(Long connectionId) {
        this.connectionId = connectionId;
    }

    public String getFeature() {
        return feature;
    }

    public void setFeature(String feature) {
        this.feature = feature;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public Integer getInputTokens() {
        return inputTokens;
    }

    public void setInputTokens(Integer inputTokens) {
        this.inputTokens = inputTokens;
    }

    public Integer getOutputTokens() {
        return outputTokens;
    }

    public void setOutputTokens(Integer outputTokens) {
        this.outputTokens = outputTokens;
    }

    public Integer getDurationMs() {
        return durationMs;
    }

    public void setDurationMs(Integer durationMs) {
        this.durationMs = durationMs;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    /** The sealed prompt, or null. */
    @JsonIgnore
    public String getPrompt() {
        return prompt;
    }

    public void setPrompt(String prompt) {
        this.prompt = prompt;
    }

    /** The sealed response, or null. */
    @JsonIgnore
    public String getResponse() {
        return response;
    }

    public void setResponse(String response) {
        this.response = response;
    }
}
