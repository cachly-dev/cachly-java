package dev.cachly;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * Client for managing Cloudflare Edge Cache for a cachly instance.
 *
 * <p>Provides methods to get/set configuration, purge cache, and retrieve statistics.
 * Obtain via {@link CachlyClient#edge()}.
 *
 * <h2>Example usage</h2>
 * <pre>{@code
 * EdgeCacheClient edge = client.edge();
 *
 * // Enable edge caching with 120s TTL
 * EdgeCacheConfig cfg = edge.setConfig(
 *     EdgeCacheConfigUpdate.builder()
 *         .enabled(true)
 *         .edgeTtl(120)
 *         .build()
 * );
 *
 * // Purge specific namespaces
 * EdgePurgeResult result = edge.purge(
 *     EdgePurgeOptions.forNamespaces(List.of("cachly:sem:qa"))
 * );
 *
 * // Check stats
 * EdgeCacheStats stats = edge.stats();
 * System.out.printf("Hit rate: %.1f%%\n", stats.getHitRate() * 100);
 * }</pre>
 */
public class EdgeCacheClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final String baseUrl;

    /**
     * Create a new EdgeCacheClient.
     *
     * @param edgeApiUrl Edge Cache Management API URL (e.g., https://api.cachly.dev/v1/edge/{token})
     */
    public EdgeCacheClient(String edgeApiUrl) {
        this.baseUrl = edgeApiUrl.replaceAll("/+$", "");
    }

    /**
     * Get the current edge cache configuration.
     *
     * @return current configuration
     */
    public EdgeCacheConfig getConfig() {
        return doRequest("GET", "/config", null, EdgeCacheConfig.class);
    }

    /**
     * Get configuration asynchronously.
     */
    public CompletableFuture<EdgeCacheConfig> getConfigAsync() {
        return CompletableFuture.supplyAsync(this::getConfig);
    }

    /**
     * Update the edge cache configuration.
     *
     * @param update configuration update
     * @return updated configuration
     */
    public EdgeCacheConfig setConfig(EdgeCacheConfigUpdate update) {
        return doRequest("PUT", "/config", update, EdgeCacheConfig.class);
    }

    /**
     * Set configuration asynchronously.
     */
    public CompletableFuture<EdgeCacheConfig> setConfigAsync(EdgeCacheConfigUpdate update) {
        return CompletableFuture.supplyAsync(() -> setConfig(update));
    }

    /**
     * Delete the edge cache configuration (disables edge caching).
     */
    public void deleteConfig() {
        doRequest("DELETE", "/config", null, Void.class);
    }

    /**
     * Delete configuration asynchronously.
     */
    public CompletableFuture<Void> deleteConfigAsync() {
        return CompletableFuture.runAsync(this::deleteConfig);
    }

    /**
     * Purge cached entries from the Cloudflare CDN.
     *
     * @param options purge options (namespaces or URLs); pass null to purge all
     * @return purge result with count and affected URLs
     */
    public EdgePurgeResult purge(EdgePurgeOptions options) {
        Object body = options != null ? options : new EdgePurgeOptions();
        return doRequest("POST", "/purge", body, EdgePurgeResult.class);
    }

    /**
     * Purge all cached entries.
     */
    public EdgePurgeResult purge() {
        return purge(null);
    }

    /**
     * Purge asynchronously.
     */
    public CompletableFuture<EdgePurgeResult> purgeAsync(EdgePurgeOptions options) {
        return CompletableFuture.supplyAsync(() -> purge(options));
    }

    /**
     * Get edge cache hit/miss statistics.
     *
     * @return cache statistics
     */
    public EdgeCacheStats stats() {
        return doRequest("GET", "/stats", null, EdgeCacheStats.class);
    }

    /**
     * Get stats asynchronously.
     */
    public CompletableFuture<EdgeCacheStats> statsAsync() {
        return CompletableFuture.supplyAsync(this::stats);
    }

    // ── Internal HTTP helper ──────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private <T> T doRequest(String method, String path, Object body, Class<T> responseType) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Accept", "application/json");

            if (body != null) {
                String json = MAPPER.writeValueAsString(body);
                builder.header("Content-Type", "application/json")
                       .method(method, HttpRequest.BodyPublishers.ofString(json));
            } else if ("DELETE".equals(method)) {
                builder.DELETE();
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }

            HttpResponse<String> resp = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());

            if (resp.statusCode() >= 400) {
                throw new CachlyException("Edge API error " + resp.statusCode() + ": " + resp.body());
            }

            if (responseType == Void.class || resp.statusCode() == 204 || resp.body() == null || resp.body().isEmpty()) {
                return null;
            }

            return MAPPER.readValue(resp.body(), responseType);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new CachlyException("Edge API request failed: " + method + " " + path, e);
        }
    }
}

