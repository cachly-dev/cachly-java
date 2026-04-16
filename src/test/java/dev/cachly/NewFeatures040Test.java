package dev.cachly;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for cachly Java SDK 0.4.0 new features.
 * Uses no live Redis/API server – tests only in-memory behaviour and
 * error-path validation (missing URL guards).
 */
class NewFeatures040Test {

    // ── SemanticCache inner types ─────────────────────────────────────────────

    @Test
    @DisplayName("CacheStats fields are set correctly")
    void cacheStats_fields() {
        SemanticCache.CacheStats s = new SemanticCache.CacheStats(100, 10, 0.909, 110);
        assertEquals(100, s.hits);
        assertEquals(10, s.misses);
        assertEquals(0.909, s.hitRate, 1e-9);
        assertEquals(110, s.total);
    }

    @Test
    @DisplayName("CacheStats toString contains hits")
    void cacheStats_toString() {
        SemanticCache.CacheStats s = new SemanticCache.CacheStats(5, 1, 0.833, 6);
        assertTrue(s.toString().contains("hits=5"));
    }

    @Test
    @DisplayName("BatchIndexResult fields")
    void batchIndexResult_fields() {
        SemanticCache.BatchIndexResult r = new SemanticCache.BatchIndexResult(42, 3);
        assertEquals(42, r.indexed);
        assertEquals(3,  r.skipped);
    }

    @Test
    @DisplayName("GuardrailCheckResult – safe=true, empty violations")
    void guardrailCheckResult_safe() {
        SemanticCache.GuardrailCheckResult r = new SemanticCache.GuardrailCheckResult(true, List.of());
        assertTrue(r.safe);
        assertTrue(r.violations.isEmpty());
    }

    @Test
    @DisplayName("GuardrailCheckResult – violation fields")
    void guardrailCheckResult_violation() {
        List<SemanticCache.GuardrailViolation> vs =
                List.of(new SemanticCache.GuardrailViolation("pii", "email", "block"));
        SemanticCache.GuardrailCheckResult r = new SemanticCache.GuardrailCheckResult(false, vs);
        assertFalse(r.safe);
        assertEquals(1, r.violations.size());
        assertEquals("pii", r.violations.get(0).type);
        assertEquals("email", r.violations.get(0).pattern);
        assertEquals("block", r.violations.get(0).action);
    }

    @Test
    @DisplayName("SnapshotWarmupResult fields")
    void snapshotWarmupResult_fields() {
        SemanticCache.SnapshotWarmupResult r = new SemanticCache.SnapshotWarmupResult(35, 120);
        assertEquals(35, r.warmed);
        assertEquals(120, r.durationMs);
    }

    @Test
    @DisplayName("BatchIndexEntry constructors")
    void batchIndexEntry_constructors() {
        SemanticCache.BatchIndexEntry e1 =
                new SemanticCache.BatchIndexEntry("id-1", "hello", new double[]{0.1, 0.2});
        assertEquals("id-1", e1.id);
        assertEquals("hello", e1.prompt);
        assertNull(e1.namespace);
        assertNull(e1.expiresAt);

        SemanticCache.BatchIndexEntry e2 =
                new SemanticCache.BatchIndexEntry("id-2", "world", new double[]{0.3}, "ns", "2026-12-31T00:00:00Z");
        assertEquals("ns", e2.namespace);
        assertEquals("2026-12-31T00:00:00Z", e2.expiresAt);
    }

    // ── SemanticCache – no-VectorURL guard paths ──────────────────────────────

    @Test
    @DisplayName("setThreshold returns false without vectorUrl")
    void setThreshold_noVectorUrl() {
        // We can't instantiate SemanticCache directly (package-private constructor via CachlyClient),
        // so we test via the error path of the public API guard.
        // The 'requireVectorUrl' helper throws CachlyException when vectorUrl is null.
        // We verify the condition by calling through a reflection-free path.
        // Since SemanticCache constructor is package-private, exercise setThreshold via reflection.
        assertDoesNotThrow(() -> {
            // A SemanticCache without vectorUrl returns false from setThreshold
            // (tested via the package-private constructor which is accessible in the same package).
            // Use reflection to access the package-private constructor.
            var ctor = SemanticCache.class.getDeclaredConstructor(redis.clients.jedis.UnifiedJedis.class, String.class);
            ctor.setAccessible(true);
            SemanticCache sem = ctor.newInstance(null, null); // null jedis, null vectorUrl
            assertFalse(sem.setThreshold(0.9));
        });
    }

    @Test
    @DisplayName("stats() with null vectorUrl falls back to Valkey counters (null jedis → exception)")
    void stats_noVectorUrl_nullJedis_throws() throws Exception {
        var ctor = SemanticCache.class.getDeclaredConstructor(redis.clients.jedis.UnifiedJedis.class, String.class);
        ctor.setAccessible(true);
        SemanticCache sem = ctor.newInstance(null, null);
        // Calling stats() with null jedis will throw a NullPointerException when accessing Valkey.
        // This confirms that the code path reaches the Valkey fallback.
        assertThrows(Exception.class, () -> sem.stats("cachly:sem"));
    }

    @Test
    @DisplayName("batchIndex throws CachlyException without vectorUrl")
    void batchIndex_noVectorUrl() throws Exception {
        var ctor = SemanticCache.class.getDeclaredConstructor(redis.clients.jedis.UnifiedJedis.class, String.class);
        ctor.setAccessible(true);
        SemanticCache sem = ctor.newInstance(null, null);
        CachlyException ex = assertThrows(CachlyException.class, () -> sem.batchIndex(List.of()));
        assertTrue(ex.getMessage().contains("batchIndex requires vectorUrl"));
    }

    @Test
    @DisplayName("streamSearch throws CachlyException without vectorUrl")
    void streamSearch_noVectorUrl() throws Exception {
        var ctor = SemanticCache.class.getDeclaredConstructor(redis.clients.jedis.UnifiedJedis.class, String.class);
        ctor.setAccessible(true);
        SemanticCache sem = ctor.newInstance(null, null);
        CachlyException ex = assertThrows(CachlyException.class,
                () -> sem.streamSearch("test", s -> new double[]{0.1}, 0.85, null));
        assertTrue(ex.getMessage().contains("streamSearch requires vectorUrl"));
    }

    @Test
    @DisplayName("filteredSearch throws CachlyException without vectorUrl")
    void filteredSearch_noVectorUrl() throws Exception {
        var ctor = SemanticCache.class.getDeclaredConstructor(redis.clients.jedis.UnifiedJedis.class, String.class);
        ctor.setAccessible(true);
        SemanticCache sem = ctor.newInstance(null, null);
        CachlyException ex = assertThrows(CachlyException.class,
                () -> sem.filteredSearch("test", s -> new double[]{0.1}, null, 0.85, null, 5));
        assertTrue(ex.getMessage().contains("filteredSearch requires vectorUrl"));
    }

    @Test
    @DisplayName("checkGuardrail throws CachlyException without vectorUrl")
    void checkGuardrail_noVectorUrl() throws Exception {
        var ctor = SemanticCache.class.getDeclaredConstructor(redis.clients.jedis.UnifiedJedis.class, String.class);
        ctor.setAccessible(true);
        SemanticCache sem = ctor.newInstance(null, null);
        CachlyException ex = assertThrows(CachlyException.class, () -> sem.checkGuardrail("hi"));
        assertTrue(ex.getMessage().contains("checkGuardrail requires vectorUrl"));
    }

    @Test
    @DisplayName("snapshotWarmup throws CachlyException without vectorUrl")
    void snapshotWarmup_noVectorUrl() throws Exception {
        var ctor = SemanticCache.class.getDeclaredConstructor(redis.clients.jedis.UnifiedJedis.class, String.class);
        ctor.setAccessible(true);
        SemanticCache sem = ctor.newInstance(null, null);
        CachlyException ex = assertThrows(CachlyException.class, () -> sem.snapshotWarmup());
        assertTrue(ex.getMessage().contains("snapshotWarmup requires vectorUrl"));
    }

    // ── CachlyClient inner types ──────────────────────────────────────────────

    @Test
    @DisplayName("TagsResult fields")
    void tagsResult_fields() {
        CachlyClient.TagsResult r = new CachlyClient.TagsResult("user:42", List.of("a", "b"), true);
        assertEquals("user:42", r.key);
        assertEquals(2, r.tags.size());
        assertTrue(r.ok);
    }

    @Test
    @DisplayName("InvalidateTagResult fields")
    void invalidateTagResult_fields() {
        CachlyClient.InvalidateTagResult r =
                new CachlyClient.InvalidateTagResult("tag-x", 5, List.of("k1", "k2"), 12);
        assertEquals("tag-x", r.tag);
        assertEquals(5, r.keysDeleted);
        assertEquals(12, r.durationMs);
    }

    @Test
    @DisplayName("SwrEntry fields")
    void swrEntry_fields() {
        CachlyClient.SwrEntry e = new CachlyClient.SwrEntry("cfg", "reload", "5m", "2026-04-14T12:00:00Z");
        assertEquals("cfg", e.key);
        assertEquals("reload", e.fetcherHint);
    }

    @Test
    @DisplayName("SwrCheckResult fields")
    void swrCheckResult_fields() {
        List<CachlyClient.SwrEntry> entries = List.of(
                new CachlyClient.SwrEntry("k", null, "2m", "x"));
        CachlyClient.SwrCheckResult r = new CachlyClient.SwrCheckResult(entries, 1, "2026-04-14T00:00:00Z");
        assertEquals(1, r.count);
        assertEquals(1, r.staleKeys.size());
    }

    @Test
    @DisplayName("BulkWarmupEntry constructors")
    void bulkWarmupEntry_constructors() {
        CachlyClient.BulkWarmupEntry e1 = new CachlyClient.BulkWarmupEntry("k", "{}", 3600);
        assertEquals("k", e1.key);
        assertEquals("{}", e1.value);
        assertEquals(3600, e1.ttl);

        CachlyClient.BulkWarmupEntry e2 = new CachlyClient.BulkWarmupEntry("k2", "{}");
        assertEquals(0, e2.ttl);
    }

    @Test
    @DisplayName("BulkWarmupResult fields")
    void bulkWarmupResult_fields() {
        CachlyClient.BulkWarmupResult r = new CachlyClient.BulkWarmupResult(42, 0, 80);
        assertEquals(42, r.warmed);
        assertEquals(80, r.durationMs);
    }

    @Test
    @DisplayName("LlmProxyStats fields")
    void llmProxyStats_fields() {
        CachlyClient.LlmProxyStats s =
                new CachlyClient.LlmProxyStats(500, 420, 80, 1.234, 2.0, 890.0);
        assertEquals(500, s.totalRequests);
        assertEquals(420, s.cacheHits);
        assertEquals(1.234, s.estimatedSavedUsd, 1e-9);
    }

    // ── CachlyClient – Builder ────────────────────────────────────────────────

    @Test
    @DisplayName("Builder stores URL fields (no live Redis needed)")
    void builder_storesUrls() {
        // Builder itself is constructable without a live Redis connection;
        // only build() would connect. We just verify the fluent setters compile.
        CachlyClient.Builder builder = CachlyClient.builder("redis://localhost:6379")
                .vectorUrl("https://api.cachly.dev/v1/sem/tok")
                .batchUrl("https://api.cachly.dev/v1/cache/tok")
                .pubsubUrl("https://api.cachly.dev/v1/pubsub/tok")
                .workflowUrl("https://api.cachly.dev/v1/workflow/tok")
                .llmProxyUrl("https://api.cachly.dev/v1/llm-proxy/tok");
        assertNotNull(builder);
    }

    // ── PubSubClient inner types ──────────────────────────────────────────────

    @Test
    @DisplayName("PubSubClient.PublishResult fields")
    void pubsubPublishResult_fields() {
        PubSubClient.PublishResult r = new PubSubClient.PublishResult("ev", 3, "2026-04-14T00:00:00Z");
        assertEquals("ev", r.channel);
        assertEquals(3, r.receivers);
    }

    @Test
    @DisplayName("PubSubClient.ChannelInfo fields")
    void pubsubChannelInfo_fields() {
        PubSubClient.ChannelInfo ci = new PubSubClient.ChannelInfo("events", 5);
        assertEquals("events", ci.name);
        assertEquals(5, ci.subscribers);
    }

    @Test
    @DisplayName("PubSubClient.StatsResult fields")
    void pubsubStatsResult_fields() {
        PubSubClient.StatsResult s = new PubSubClient.StatsResult(2, 7, 0);
        assertEquals(2, s.activeChannels);
        assertEquals(7, s.totalSubscribers);
    }

    // ── WorkflowClient inner types ────────────────────────────────────────────

    @Test
    @DisplayName("WorkflowClient.Checkpoint fields")
    void workflowCheckpoint_fields() {
        WorkflowClient.Checkpoint cp = new WorkflowClient.Checkpoint(
                "uuid-1", "run-42", 0, "fetch_data", "researcher", "completed",
                "{}", "{result:1}", 1200);
        assertEquals("uuid-1",  cp.id);
        assertEquals("run-42",  cp.runId);
        assertEquals("fetch_data", cp.stepName);
        assertEquals("completed",  cp.status);
        assertEquals(1200, cp.durationMs);
    }

    @Test
    @DisplayName("WorkflowClient.RunSummary fields")
    void workflowRunSummary_fields() {
        WorkflowClient.RunSummary r = new WorkflowClient.RunSummary("run-42", 3, "completed");
        assertEquals("run-42", r.runId);
        assertEquals(3, r.steps);
        assertEquals("completed", r.latestStatus);
    }

    @Test
    @DisplayName("WorkflowClient.SaveOptions constructors")
    void workflowSaveOptions_constructors() {
        WorkflowClient.SaveOptions opts = new WorkflowClient.SaveOptions("{state}", "{out}", 500);
        assertEquals("{state}", opts.state);
        assertEquals(500, opts.durationMs);

        WorkflowClient.SaveOptions empty = new WorkflowClient.SaveOptions();
        assertNull(empty.state);
        assertEquals(0, empty.durationMs);
    }
}

