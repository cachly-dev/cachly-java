package dev.cachly;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Workflow checkpoint client for agent workflows.
 * Obtain via {@link CachlyClient#workflow()}.
 */
public class WorkflowClient {

    // ── Inner types ───────────────────────────────────────────────────────────

    /** A single saved workflow checkpoint. */
    public static final class Checkpoint {
        public final String id;
        public final String runId;
        public final int    step;
        public final String stepName;
        public final String agentName;
        public final String status;
        public final String state;
        public final String output;
        public final int    durationMs;

        public Checkpoint(String id, String runId, int step, String stepName,
                          String agentName, String status,
                          String state, String output, int durationMs) {
            this.id         = id;
            this.runId      = runId;
            this.step       = step;
            this.stepName   = stepName;
            this.agentName  = agentName;
            this.status     = status;
            this.state      = state;
            this.output     = output;
            this.durationMs = durationMs;
        }
    }

    /** Summary of a workflow run (returned by {@link #listRuns()}). */
    public static final class RunSummary {
        public final String runId;
        public final int    steps;
        public final String latestStatus;

        public RunSummary(String runId, int steps, String latestStatus) {
            this.runId        = runId;
            this.steps        = steps;
            this.latestStatus = latestStatus;
        }
    }

    /** Optional parameters for {@link #save(String, String, SaveOptions)}. */
    public static final class SaveOptions {
        public final String state;
        public final String output;
        public final int    durationMs;

        public SaveOptions(String state, String output, int durationMs) {
            this.state      = state;
            this.output     = output;
            this.durationMs = durationMs;
        }

        public SaveOptions() {
            this(null, null, 0);
        }
    }

    // ── Implementation ────────────────────────────────────────────────────────

    private final String       workflowUrl;
    private final HttpClient   http;
    private final ObjectMapper mapper;

    WorkflowClient(String workflowUrl, HttpClient http, ObjectMapper mapper) {
        this.workflowUrl = workflowUrl;
        this.http        = http;
        this.mapper      = mapper;
    }

    /** Convenience constructor; prefer {@link CachlyClient#workflow()} instead. */
    WorkflowClient(String workflowUrl) {
        this(workflowUrl,
             HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
             new ObjectMapper());
    }

    private JsonNode httpSync(String method, String url, Object body) throws CachlyException {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json");
            if (body != null) {
                String json = mapper.writeValueAsString(body);
                b.header("Content-Type", "application/json")
                 .method(method, HttpRequest.BodyPublishers.ofString(json));
            } else if ("DELETE".equals(method)) {
                b.DELETE();
            } else {
                b.method(method, HttpRequest.BodyPublishers.noBody());
            }
            HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400)
                throw new CachlyException("cachly workflow " + method + " " + url + " → " + resp.statusCode());
            String rb = resp.body();
            return (rb == null || rb.isEmpty()) ? mapper.createObjectNode() : mapper.readTree(rb);
        } catch (CachlyException e) {
            throw e;
        } catch (Exception e) {
            throw new CachlyException("cachly workflow request failed: " + method + " " + url, e);
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private Checkpoint toCheckpoint(JsonNode n) {
        return new Checkpoint(
                n.path("id").asText(""),
                n.path("run_id").asText(""),
                n.path("step_index").asInt(0),
                n.path("step_name").asText(""),
                n.path("agent_name").asText(""),
                n.path("status").asText(""),
                n.path("state").asText(null),
                n.path("output").asText(null),
                (int) n.path("duration_ms").asLong(0));
    }

    private RunSummary toRunSummary(JsonNode n) {
        return new RunSummary(
                n.path("run_id").asText(""),
                n.path("steps").asInt(0),
                n.path("latest_status").asText(""));
    }

    /**
     * Save a workflow checkpoint.
     * {@code POST {workflowUrl}/checkpoints}
     */
    public Checkpoint save(String runId, String stepName, SaveOptions opts) throws CachlyException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("run_id",    runId);
        body.put("step_name", stepName);
        if (opts != null) {
            if (opts.state  != null) body.put("state",       opts.state);
            if (opts.output != null) body.put("output",      opts.output);
            if (opts.durationMs > 0) body.put("duration_ms", opts.durationMs);
        }
        return toCheckpoint(httpSync("POST", workflowUrl + "/checkpoints", body));
    }

    /** Save with default options. */
    public Checkpoint save(String runId, String stepName) throws CachlyException {
        return save(runId, stepName, null);
    }

    /**
     * List all workflow runs.
     * {@code GET {workflowUrl}/runs}
     */
    public List<RunSummary> listRuns() throws CachlyException {
        JsonNode n = httpSync("GET", workflowUrl + "/runs", null);
        List<RunSummary> result = new ArrayList<>();
        JsonNode arr = n.isArray() ? n : n.path("runs");
        for (JsonNode run : arr) result.add(toRunSummary(run));
        return result;
    }

    /**
     * Get all checkpoints for a run.
     * {@code GET {workflowUrl}/runs/:runId}
     */
    public List<Checkpoint> getRun(String runId) throws CachlyException {
        JsonNode n = httpSync("GET", workflowUrl + "/runs/" + enc(runId), null);
        List<Checkpoint> result = new ArrayList<>();
        JsonNode arr = n.path("checkpoints");
        if (!arr.isMissingNode() && arr.isArray()) {
            for (JsonNode cp : arr) result.add(toCheckpoint(cp));
        } else if (n.isArray()) {
            for (JsonNode cp : n) result.add(toCheckpoint(cp));
        }
        return result;
    }

    /**
     * Get the latest checkpoint for a run.
     * {@code GET {workflowUrl}/runs/:runId/latest}
     */
    public Checkpoint latest(String runId) throws CachlyException {
        return toCheckpoint(httpSync("GET", workflowUrl + "/runs/" + enc(runId) + "/latest", null));
    }

    /**
     * Delete all checkpoints for a run.
     * {@code DELETE {workflowUrl}/runs/:runId}
     */
    public void deleteRun(String runId) throws CachlyException {
        httpSync("DELETE", workflowUrl + "/runs/" + enc(runId), null);
    }
}
