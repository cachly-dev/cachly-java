package dev.cachly;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.UnifiedJedis;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Official Java client for <a href="https://cachly.dev">cachly.dev</a> managed
 * Valkey/Redis instances.
 *
 * <p>Wraps Jedis with a typed API and optional semantic AI caching.
 * Thread-safe – one instance per application is recommended.
 *
 * <h2>Quick start</h2>
 * <pre>{@code
 * try (CachlyClient cache = CachlyClient.connect(System.getenv("CACHLY_URL"))) {
 *
 *     // Simple key/value
 *     cache.set("user:42", Map.of("name", "Alice"), 300);
 *     Map<?,?> user = cache.get("user:42", Map.class);
 *
 *     // Semantic AI cache with pgvector API (Speed / Business tiers)
 *     SemanticResult<String> result = cache.semantic().getOrSet(
 *         question,
 *         () -> openAi.ask(question),
 *         text -> openAi.embed(text),
 *         0.92
 *     );
 *     System.out.println(result.isHit() ? "⚡ hit" : "🔄 miss");
 * }
 * }</pre>
 */
public final class CachlyClient implements Closeable {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Lua script for atomic lock release. */
    private static final String RELEASE_SCRIPT =
        "if redis.call('get', KEYS[1]) == ARGV[1] then " +
        "  return redis.call('del', KEYS[1]) " +
        "else " +
        "  return 0 " +
        "end";

    private final UnifiedJedis jedis;
    private final SemanticCache semanticCache;
    private final String batchUrl;
    private final String pubsubUrl;
    private final String workflowUrl;
    private final String llmProxyUrl;
    private final String edgeUrl;
    private final EdgeCacheClient edgeClient;

    /** Full constructor used by {@link Builder} and all factory methods. */
    private CachlyClient(UnifiedJedis jedis, String vectorUrl, String batchUrl,
                         String pubsubUrl, String workflowUrl, String llmProxyUrl,
                         String edgeUrl, String edgeApiUrl) {
        this.jedis       = jedis;
        this.semanticCache = new SemanticCache(jedis, vectorUrl);
        this.batchUrl    = trimSlash(batchUrl);
        this.pubsubUrl   = trimSlash(pubsubUrl);
        this.workflowUrl = trimSlash(workflowUrl);
        this.llmProxyUrl = trimSlash(llmProxyUrl);
        this.edgeUrl     = trimSlash(edgeUrl);
        this.edgeClient  = edgeApiUrl != null ? new EdgeCacheClient(edgeApiUrl) : null;
    }
    private static String trimSlash(String url) { return url != null ? url.replaceAll("/+$", "") : null; }

    /** Legacy 7-arg constructor (backward compatible). */
    private CachlyClient(UnifiedJedis jedis, String vectorUrl, String batchUrl,
                         String pubsubUrl, String workflowUrl, String llmProxyUrl) {
        this(jedis, vectorUrl, batchUrl, pubsubUrl, workflowUrl, llmProxyUrl, null, null);
    }

    /** Legacy 3-arg constructor. */
    private CachlyClient(UnifiedJedis jedis, String vectorUrl, String batchUrl) {
        this(jedis, vectorUrl, batchUrl, null, null, null, null, null);
    }

    /**
     * Connect to a cachly instance by URL (no pgvector API).
     *
     * @param url Redis connection URL: {@code redis://:password@host:port}
     */
    public static CachlyClient connect(String url) {
        return new CachlyClient(new JedisPooled(URI.create(url)), null, null);
    }

    /**
     * Connect to a cachly instance with pgvector API support (HNSW O(log n)).
     *
     * @param url       Redis connection URL: {@code redis://:password@host:port}
     * @param vectorUrl pgvector API URL: {@code https://api.cachly.dev/v1/sem/{token}}
     *                  Pass {@code null} to disable API mode (falls back to SCAN).
     */
    public static CachlyClient connect(String url, String vectorUrl) {
        return new CachlyClient(new JedisPooled(URI.create(url)), vectorUrl, null);
    }

    /**
     * Connect to a cachly instance with full API support.
     *
     * @param url       Redis connection URL: {@code redis://:password@host:port}
     * @param vectorUrl pgvector API URL (or {@code null}).
     * @param batchUrl  KV Batch API URL: {@code https://api.cachly.dev/v1/cache/{token}}
     *                  When set, {@link #batch} sends all ops in one HTTP request.
     */
    public static CachlyClient connect(String url, String vectorUrl, String batchUrl) {
        return new CachlyClient(new JedisPooled(URI.create(url)), vectorUrl, batchUrl);
    }

    // ── Basic operations ──────────────────────────────────────────────────────

    /**
     * Retrieve a value by key and deserialize to {@code type}.
     *
     * @return deserialized value, or {@code null} when not found
     */
    public <T> T get(String key, Class<T> type) {
        String raw = jedis.get(key);
        if (raw == null) return null;
        try {
            return MAPPER.readValue(raw, type);
        } catch (JsonProcessingException e) {
            throw new CachlyException("Failed to deserialize value for key: " + key, e);
        }
    }

    /**
     * Store a value as JSON. Pass {@code ttlSeconds > 0} for automatic expiry.
     */
    public void set(String key, Object value, long ttlSeconds) {
        try {
            String json = MAPPER.writeValueAsString(value);
            if (ttlSeconds > 0) {
                jedis.setex(key, ttlSeconds, json);
            } else {
                jedis.set(key, json);
            }
        } catch (JsonProcessingException e) {
            throw new CachlyException("Failed to serialize value for key: " + key, e);
        }
    }

    /** Store a value without TTL. */
    public void set(String key, Object value) { set(key, value, 0); }

    /**
     * Delete one or more keys.
     *
     * @return number of keys deleted
     */
    public long del(String... keys) { return jedis.del(keys); }

    /** Check whether a key exists. */
    public boolean exists(String key) { return jedis.exists(key); }

    /**
     * Update TTL for an existing key.
     *
     * @param seconds new TTL in seconds
     */
    public void expire(String key, long seconds) { jedis.expire(key, seconds); }

    /**
     * Return the remaining TTL for a key in seconds.
     *
     * @return seconds remaining; {@code -1} if no TTL; {@code -2} if key not found
     */
    public long ttl(String key) { return jedis.ttl(key); }

    /**
     * Check connectivity to the cache server.
     *
     * @return {@code true} if the server is reachable and responds to PING
     */
    public boolean ping() {
        try {
            return "PONG".equalsIgnoreCase(jedis.ping());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Atomically increment a counter.
     *
     * @return new value after increment
     */
    public long incr(String key) { return jedis.incr(key); }

    /**
     * Get-or-set: return cached value or call {@code fn}, cache and return.
     *
     * @param ttlSeconds TTL for newly cached entry; {@code 0} = no expiry
     */
    public <T> T getOrSet(String key, Supplier<T> fn, Class<T> type, long ttlSeconds) {
        T cached = get(key, type);
        if (cached != null) return cached;
        T value = fn.get();
        set(key, value, ttlSeconds);
        return value;
    }

    /** Get-or-set without TTL. */
    public <T> T getOrSet(String key, Supplier<T> fn, Class<T> type) {
        return getOrSet(key, fn, type, 0);
    }

    // ── Bulk operations ───────────────────────────────────────────────────────

    /**
     * One item in a bulk {@link #mset} call.
     */
    public static final class MSetItem {
        public final String key;
        public final Object value;
        /** TTL in seconds; {@code 0} = no expiry. */
        public final long ttlSeconds;

        public MSetItem(String key, Object value, long ttlSeconds) {
            this.key = key; this.value = value; this.ttlSeconds = ttlSeconds;
        }
        public MSetItem(String key, Object value) { this(key, value, 0); }
    }

    /**
     * Set multiple key-value pairs in a single pipeline round-trip.
     * Supports per-key TTL – unlike native MSET which has no expiry option.
     *
     * <pre>{@code
     * cache.mset(List.of(
     *     new CachlyClient.MSetItem("user:1", Map.of("name", "Alice"), 300),
     *     new CachlyClient.MSetItem("user:2", Map.of("name", "Bob"))
     * ));
     * }</pre>
     */
    public void mset(List<MSetItem> items) {
        if (items.isEmpty()) return;
        try (Pipeline pipe = ((JedisPooled) jedis).pipelined()) {
            for (MSetItem item : items) {
                try {
                    String json = MAPPER.writeValueAsString(item.value);
                    if (item.ttlSeconds > 0) {
                        pipe.setex(item.key, item.ttlSeconds, json);
                    } else {
                        pipe.set(item.key, json);
                    }
                } catch (JsonProcessingException e) {
                    throw new CachlyException("Failed to serialize value for key: " + item.key, e);
                }
            }
            pipe.sync();
        }
    }

    /**
     * Retrieve multiple keys in one round-trip (native MGET).
     * Returns a list in the same order as {@code keys}; missing keys return {@code null}.
     *
     * <pre>{@code
     * List<String> vals = cache.mget(List.of("user:1", "user:2"), String.class);
     * }</pre>
     *
     * @param <T>  target type for each value
     * @param keys list of keys to fetch
     * @param type class to deserialize each value into
     * @return list of values (null for missing keys)
     */
    public <T> List<T> mget(List<String> keys, Class<T> type) {
        if (keys.isEmpty()) return List.of();
        List<String> raws = jedis.mget(keys.toArray(new String[0]));
        List<T> result = new ArrayList<>(raws.size());
        for (String raw : raws) {
            if (raw == null) { result.add(null); continue; }
            try {
                result.add(MAPPER.readValue(raw, type));
            } catch (JsonProcessingException e) {
                throw new CachlyException("Failed to deserialize mget value", e);
            }
        }
        return result;
    }

    // ── Distributed lock ──────────────────────────────────────────────────────

    /**
     * Handle returned by a successful {@link #lock} call.
     * Call {@link #release()} in a {@code finally} block to free the lock early.
     */
    public final class LockHandle implements AutoCloseable {
        private final String lockKey;
        private final String token;
        private volatile boolean released = false;

        private LockHandle(String lockKey, String token) {
            this.lockKey = lockKey;
            this.token = token;
        }

        /** Unique fencing token for this lock acquisition. */
        public String getToken() { return token; }

        /**
         * Release the lock atomically. No-op if already expired or released.
         */
        public void release() {
            if (!released) {
                released = true;
                jedis.eval(RELEASE_SCRIPT, List.of(lockKey), List.of(token));
            }
        }

        @Override public void close() { release(); }
    }

    /**
     * Acquire a distributed lock using Redis SET NX PX (Redlock-lite pattern).
     *
     * <p>Returns a {@link LockHandle} on success, or {@code null} when all attempts
     * are exhausted. The lock auto-expires after {@code ttlMs} to prevent deadlocks.
     *
     * <pre>{@code
     * try (CachlyClient.LockHandle lock = cache.lock("job:42", 5000, 5)) {
     *     if (lock == null) throw new IllegalStateException("Busy");
     *     processJob();
     * }
     * }</pre>
     *
     * @param key             Resource identifier (prefixed with {@code cachly:lock:}).
     * @param ttlMs           Safety TTL in milliseconds.
     * @param retries         Max acquire attempts (default 3).
     * @param retryDelayMs    Milliseconds between retries (default 50).
     * @return LockHandle or {@code null}
     */
    public LockHandle lock(String key, long ttlMs, int retries, long retryDelayMs) {
        String lockKey = "cachly:lock:" + key;
        String token = UUID.randomUUID().toString();
        for (int attempt = 0; attempt <= retries; attempt++) {
            String result = jedis.set(lockKey, token, redis.clients.jedis.params.SetParams.setParams().nx().px(ttlMs));
            if ("OK".equals(result)) {
                return new LockHandle(lockKey, token);
            }
            if (attempt < retries) {
                try { Thread.sleep(retryDelayMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
        }
        return null;
    }

    /** Acquire a distributed lock with default retry settings (3 retries, 50 ms delay). */
    public LockHandle lock(String key, long ttlMs) {
        return lock(key, ttlMs, 3, 50);
    }

    // ── Batch API ─────────────────────────────────────────────────────────────

    /**
     * A single operation for {@link #batch}.
     */
    public static final class BatchOp {
        public final String op;
        public final String key;
        public final String value;
        public final Long ttl;

        private BatchOp(String op, String key, String value, Long ttl) {
            this.op = op; this.key = key; this.value = value; this.ttl = ttl;
        }
        public static BatchOp get(String key)                              { return new BatchOp("get",    key, null, null); }
        public static BatchOp set(String key, String value)                { return new BatchOp("set",    key, value, null); }
        public static BatchOp set(String key, String value, long ttlSecs)  { return new BatchOp("set",    key, value, ttlSecs); }
        public static BatchOp del(String key)                              { return new BatchOp("del",    key, null, null); }
        public static BatchOp exists(String key)                           { return new BatchOp("exists", key, null, null); }
        public static BatchOp ttl(String key)                              { return new BatchOp("ttl",    key, null, null); }
    }

    /**
     * Result of a single operation in a {@link #batch} call.
     */
    public static final class BatchOpResult {
        /** Value for "get" ops. {@code null} = key not found. */
        public final String value;
        /** {@code true} if a "get" key existed. */
        public final boolean found;
        /** {@code true} for successful "set" and "del" (≥1 key deleted). */
        public final boolean ok;
        /** Result of "exists" ops. */
        public final boolean exists;
        /** Remaining TTL in seconds. -1 = no expiry, -2 = not found. */
        public final long ttlSeconds;
        /** Per-op error message (non-fatal). */
        public final String error;

        BatchOpResult(String value, boolean found, boolean ok, boolean exists, long ttlSeconds, String error) {
            this.value = value; this.found = found; this.ok = ok;
            this.exists = exists; this.ttlSeconds = ttlSeconds; this.error = error;
        }
        static BatchOpResult empty() { return new BatchOpResult(null, false, false, false, -2, null); }
    }

    /**
     * Execute multiple cache operations in a <b>single round-trip</b>.
     *
     * <p>When {@code batchUrl} is configured (pass to {@link #connect(String, String, String)}),
     * all ops are sent via {@code POST {batchUrl}/batch} (one HTTP request).
     * Otherwise they fall back to a Jedis pipeline.
     *
     * <pre>{@code
     * List<CachlyClient.BatchOpResult> results = cache.batch(List.of(
     *     CachlyClient.BatchOp.get("user:1"),
     *     CachlyClient.BatchOp.get("config:app"),
     *     CachlyClient.BatchOp.set("visits", Long.toString(System.currentTimeMillis()), 86400),
     * ));
     * String user   = results.get(0).value;   // null if not found
     * String config = results.get(1).value;
     * boolean ok    = results.get(2).ok;
     * }</pre>
     */
    public List<BatchOpResult> batch(List<BatchOp> ops) {
        if (ops.isEmpty()) return List.of();
        return batchUrl != null ? batchViaHttp(ops) : batchViaPipeline(ops);
    }

    private List<BatchOpResult> batchViaHttp(List<BatchOp> ops) {
        try {
            var bodyOps = new ArrayList<Map<String, Object>>();
            for (var op : ops) {
                var m = new java.util.LinkedHashMap<String, Object>();
                m.put("op", op.op); m.put("key", op.key);
                if (op.value != null) m.put("value", op.value);
                if (op.ttl != null)  m.put("ttl", op.ttl);
                bodyOps.add(m);
            }
            String body = MAPPER.writeValueAsString(Map.of("ops", bodyOps));
            HttpRequest req = HttpRequest.newBuilder(URI.create(batchUrl + "/batch"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .timeout(Duration.ofSeconds(5))
                .build();
            HttpResponse<String> resp = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode root = MAPPER.readTree(resp.body());
            JsonNode resultsNode = root.path("results");
            var out = new ArrayList<BatchOpResult>(ops.size());
            for (int i = 0; i < ops.size(); i++) {
                JsonNode r = resultsNode.path(i);
                String errMsg = r.path("error").asText(null);
                if (errMsg != null && !errMsg.isEmpty()) {
                    out.add(new BatchOpResult(null, false, false, false, -2, errMsg));
                    continue;
                }
                out.add(switch (ops.get(i).op) {
                    case "get"    -> new BatchOpResult(r.path("value").asText(null), r.path("found").asBoolean(false), false, false, -2, null);
                    case "set"    -> new BatchOpResult(null, false, r.path("ok").asBoolean(false), false, -2, null);
                    case "del"    -> new BatchOpResult(null, false, r.path("deleted").asLong(0) > 0, false, -2, null);
                    case "exists" -> new BatchOpResult(null, false, false, r.path("exists").asBoolean(false), -2, null);
                    case "ttl"    -> new BatchOpResult(null, false, false, false, r.path("ttl_seconds").asLong(-2), null);
                    default       -> BatchOpResult.empty();
                });
            }
            return out;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new CachlyException("Batch HTTP request failed", e);
        }
    }

    private List<BatchOpResult> batchViaPipeline(List<BatchOp> ops) {
        List<Object> responses;
        try (Pipeline pipe = ((JedisPooled) jedis).pipelined()) {
            for (BatchOp op : ops) {
                switch (op.op) {
                    case "get"    -> pipe.get(op.key);
                    case "set"    -> { if (op.ttl != null && op.ttl > 0) pipe.setex(op.key, op.ttl, op.value != null ? op.value : "");
                                       else pipe.set(op.key, op.value != null ? op.value : ""); }
                    case "del"    -> pipe.del(op.key);
                    case "exists" -> pipe.exists(op.key);
                    case "ttl"    -> pipe.ttl(op.key);
                    default       -> {}
                }
            }
            pipe.sync();
            responses = pipe.syncAndReturnAll();
        }
        var out = new ArrayList<BatchOpResult>(ops.size());
        for (int i = 0; i < ops.size(); i++) {
            Object v = i < responses.size() ? responses.get(i) : null;
            out.add(switch (ops.get(i).op) {
                case "get"    -> { String s = v instanceof String ? (String) v : null; yield new BatchOpResult(s, s != null, false, false, -2, null); }
                case "set"    -> new BatchOpResult(null, false, "OK".equals(v), false, -2, null);
                case "del"    -> new BatchOpResult(null, false, v instanceof Long l && l > 0, false, -2, null);
                case "exists" -> new BatchOpResult(null, false, false, v instanceof Boolean b ? b : v instanceof Long l && l > 0, -2, null);
                case "ttl"    -> new BatchOpResult(null, false, false, false, v instanceof Long l ? l : -2L, null);
                default       -> BatchOpResult.empty();
            });
        }
        return out;
    }

    // ── Streaming cache ───────────────────────────────────────────────────────

    /**
     * Cache a streaming response chunk-by-chunk via Redis RPUSH.
     *
     * <p>After all chunks are stored, an optional TTL is set on the list key.
     * Replay stored chunks with {@link #streamGet(String)}.
     *
     * @param key        Cache key.
     * @param chunks     Iterable of string chunks (e.g. LLM token stream).
     * @param ttlSeconds TTL in seconds; {@code 0} = no expiry.
     */
    public void streamSet(String key, Iterable<String> chunks, long ttlSeconds) {
        String listKey = "cachly:stream:" + key;
        jedis.del(listKey);
        for (String chunk : chunks) {
            jedis.rpush(listKey, chunk);
        }
        if (ttlSeconds > 0) {
            jedis.expire(listKey, ttlSeconds);
        }
    }

    /** Cache a streaming response without TTL. */
    public void streamSet(String key, Iterable<String> chunks) { streamSet(key, chunks, 0); }

    /**
     * Retrieve a cached stream as a lazy {@link Iterator}{@code <String>}.
     *
     * <p>Returns {@code null} on a cache miss (key absent or empty list).
     * The iterator fetches chunks one-by-one via LINDEX.
     *
     * <pre>{@code
     * Iterator<String> cached = cache.streamGet("chat:42");
     * if (cached != null) {
     *     while (cached.hasNext()) response.write(cached.next());
     * }
     * }</pre>
     */
    public Iterator<String> streamGet(String key) {
        String listKey = "cachly:stream:" + key;
        long len = jedis.llen(listKey);
        if (len == 0) return null;
        return new Iterator<>() {
            long index = 0;
            @Override public boolean hasNext() { return index < len; }
            @Override public String next() {
                return jedis.lindex(listKey, index++);
            }
        };
    }

    // ── Semantic cache ────────────────────────────────────────────────────────

    /** Access the {@link SemanticCache} helper. Available on Speed and Business tiers. */
    public SemanticCache semantic() { return semanticCache; }

    // ── Pub/Sub & Workflow factories ──────────────────────────────────────────

    /**
     * Return a {@link PubSubClient} for real-time messaging (feature U).
     * Requires {@code pubsubUrl} via {@link Builder#pubsubUrl(String)}.
     */
    public PubSubClient pubsub() {
        if (pubsubUrl == null) throw new CachlyException("pubsub() requires pubsubUrl.");
        return new PubSubClient(pubsubUrl, HttpClient.newHttpClient(), MAPPER);
    }

    /**
     * Return a {@link WorkflowClient} for agent workflow checkpoints (feature V).
     * Requires {@code workflowUrl} via {@link Builder#workflowUrl(String)}.
     */
    public WorkflowClient workflow() {
        if (workflowUrl == null) throw new CachlyException("workflow() requires workflowUrl.");
        return new WorkflowClient(workflowUrl, HttpClient.newHttpClient(), MAPPER);
    }

    /**
     * Return an {@link EdgeCacheClient} for managing Cloudflare Edge Cache (feature #5).
     * Requires {@code edgeApiUrl} via {@link Builder#edgeApiUrl(String)}.
     *
     * @return EdgeCacheClient for config, purge, and stats operations
     * @throws CachlyException if edgeApiUrl was not configured
     */
    public EdgeCacheClient edge() {
        if (edgeClient == null) throw new CachlyException("edge() requires edgeApiUrl.");
        return edgeClient;
    }

    // ── 0.4.0 – Result types ──────────────────────────────────────────────────

    /** Result of {@link #setTags} (feature L). */
    public static final class TagsResult {
        public final String key;
        public final java.util.List<String> tags;
        public final boolean ok;
        TagsResult(String key, java.util.List<String> tags, boolean ok) {
            this.key = key; this.tags = tags; this.ok = ok;
        }
    }

    /** Result of {@link #invalidateTag} (feature M). */
    public static final class InvalidateTagResult {
        public final String tag;
        public final int keysDeleted;
        public final java.util.List<String> keys;
        public final int durationMs;
        InvalidateTagResult(String tag, int keysDeleted, java.util.List<String> keys, int durationMs) {
            this.tag = tag; this.keysDeleted = keysDeleted; this.keys = keys; this.durationMs = durationMs;
        }
    }

    /** One SWR key entry (feature Q). */
    public static final class SwrEntry {
        public final String key;
        public final String fetcherHint;
        public final String staleFor;
        public final String refreshAt;
        SwrEntry(String key, String fetcherHint, String staleFor, String refreshAt) {
            this.key = key; this.fetcherHint = fetcherHint; this.staleFor = staleFor; this.refreshAt = refreshAt;
        }
    }

    /** Result of {@link #swrCheck()} (feature Q). */
    public static final class SwrCheckResult {
        public final java.util.List<SwrEntry> staleKeys;
        public final int count;
        public final String checkedAt;
        SwrCheckResult(java.util.List<SwrEntry> staleKeys, int count, String checkedAt) {
            this.staleKeys = staleKeys; this.count = count; this.checkedAt = checkedAt;
        }
    }

    /** One entry for {@link #bulkWarmup} (feature S). */
    public static final class BulkWarmupEntry {
        public final String key;
        public final String value;
        public final int ttl;
        public BulkWarmupEntry(String key, String value, int ttl) { this.key = key; this.value = value; this.ttl = ttl; }
        public BulkWarmupEntry(String key, String value) { this(key, value, 0); }
    }

    /** Result of {@link #bulkWarmup} (feature S). */
    public static final class BulkWarmupResult {
        public final int warmed;
        public final int skipped;
        public final int durationMs;
        BulkWarmupResult(int warmed, int skipped, int durationMs) {
            this.warmed = warmed; this.skipped = skipped; this.durationMs = durationMs;
        }
    }

    /** Result of {@link #llmProxyStats()} (feature W). */
    public static final class LlmProxyStats {
        public final int totalRequests;
        public final int cacheHits;
        public final int cacheMisses;
        public final double estimatedSavedUsd;
        public final double avgLatencyMsCached;
        public final double avgLatencyMsUncached;
        LlmProxyStats(int totalRequests, int cacheHits, int cacheMisses,
                      double estimatedSavedUsd, double avgLatencyMsCached, double avgLatencyMsUncached) {
            this.totalRequests = totalRequests; this.cacheHits = cacheHits; this.cacheMisses = cacheMisses;
            this.estimatedSavedUsd = estimatedSavedUsd; this.avgLatencyMsCached = avgLatencyMsCached;
            this.avgLatencyMsUncached = avgLatencyMsUncached;
        }
    }

    // ── HTTP helper (internal) ────────────────────────────────────────────────

    private JsonNode apiRequest(String method, String url, Object body) {
        try {
            HttpClient http = HttpClient.newHttpClient();
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Accept", "application/json");
            if (body != null) {
                String json = MAPPER.writeValueAsString(body);
                builder.header("Content-Type", "application/json")
                       .method(method, HttpRequest.BodyPublishers.ofString(json));
            } else if ("DELETE".equals(method)) {
                builder.DELETE();
            } else {
                builder.GET();
            }
            HttpResponse<String> resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw new CachlyException("cachly API " + method + " " + url + " returned " + resp.statusCode());
            }
            String rb = resp.body();
            return (rb != null && !rb.isEmpty()) ? MAPPER.readTree(rb) : MAPPER.createObjectNode();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new CachlyException("API request failed: " + method + " " + url, e);
        }
    }

    private String requireBatchUrl(String method) {
        if (batchUrl == null) throw new CachlyException(method + " requires batchUrl.");
        return batchUrl;
    }

    private static String encode(String s) {
        return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8);
    }

    // ── L – setTags ───────────────────────────────────────────────────────────

    /** Associate a cache key with tags (max 50) (L). Requires {@code batchUrl}. */
    public TagsResult setTags(String key, java.util.List<String> tags) {
        String url = requireBatchUrl("setTags");
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("key", key); body.put("tags", tags);
        JsonNode r = apiRequest("POST", url + "/tags", body);
        java.util.List<String> retTags = new ArrayList<>();
        r.path("tags").forEach(t -> retTags.add(t.asText()));
        return new TagsResult(r.path("key").asText(key), retTags, r.path("ok").asBoolean(false));
    }

    // ── M – invalidateTag ─────────────────────────────────────────────────────

    /** Delete all cache keys for a tag (M). Requires {@code batchUrl}. */
    public InvalidateTagResult invalidateTag(String tag) {
        String url = requireBatchUrl("invalidateTag");
        JsonNode r = apiRequest("POST", url + "/invalidate", java.util.Map.of("tag", tag));
        java.util.List<String> keys = new ArrayList<>();
        r.path("keys").forEach(k -> keys.add(k.asText()));
        return new InvalidateTagResult(r.path("tag").asText(tag),
                r.path("keys_deleted").asInt(0), keys, r.path("duration_ms").asInt(0));
    }

    // ── N – getTags ───────────────────────────────────────────────────────────

    /** Get all tags for a cache key (N). Requires {@code batchUrl}. */
    public java.util.List<String> getTags(String key) {
        String url = requireBatchUrl("getTags");
        JsonNode r = apiRequest("GET", url + "/tags/" + encode(key), null);
        java.util.List<String> tags = new ArrayList<>();
        r.path("tags").forEach(t -> tags.add(t.asText()));
        return tags;
    }

    // ── O – deleteTags ────────────────────────────────────────────────────────

    /** Remove all tags for a cache key (O). Requires {@code batchUrl}. */
    public boolean deleteTags(String key) {
        String url = requireBatchUrl("deleteTags");
        return apiRequest("DELETE", url + "/tags/" + encode(key), null).path("ok").asBoolean(true);
    }

    // ── P – swrRegister ───────────────────────────────────────────────────────

    /** Register a key for Stale-While-Revalidate (P). Requires {@code batchUrl}. */
    public boolean swrRegister(String key, int ttlSeconds, int staleWindowSeconds, String fetcherHint) {
        String url = requireBatchUrl("swrRegister");
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("key", key); body.put("ttl_seconds", ttlSeconds);
        body.put("stale_window_seconds", staleWindowSeconds);
        if (fetcherHint != null) body.put("fetcher_hint", fetcherHint);
        return apiRequest("POST", url + "/swr/register", body).path("ok").asBoolean(true);
    }
    public boolean swrRegister(String key, int ttlSeconds, int staleWindowSeconds) {
        return swrRegister(key, ttlSeconds, staleWindowSeconds, null);
    }

    // ── Q – swrCheck ──────────────────────────────────────────────────────────

    /** Return all keys currently stale (Q). Requires {@code batchUrl}. */
    public SwrCheckResult swrCheck() {
        String url = requireBatchUrl("swrCheck");
        JsonNode r = apiRequest("POST", url + "/swr/check", java.util.Map.of());
        java.util.List<SwrEntry> entries = new ArrayList<>();
        r.path("stale_keys").forEach(e -> entries.add(new SwrEntry(
                e.path("key").asText(""), e.path("fetcher_hint").asText(null),
                e.path("stale_for").asText(""), e.path("refresh_at").asText(""))));
        return new SwrCheckResult(entries, r.path("count").asInt(0), r.path("checked_at").asText(""));
    }

    // ── R – swrRemove ─────────────────────────────────────────────────────────

    /** Remove a key from the SWR registry (R). Requires {@code batchUrl}. */
    public boolean swrRemove(String key) {
        String url = requireBatchUrl("swrRemove");
        return apiRequest("DELETE", url + "/swr/" + encode(key), null).path("ok").asBoolean(true);
    }

    // ── S – bulkWarmup ────────────────────────────────────────────────────────

    /** KV Bulk-Warmup via server-side pipeline (S). Requires {@code batchUrl}. */
    public BulkWarmupResult bulkWarmup(java.util.List<BulkWarmupEntry> entries) {
        String url = requireBatchUrl("bulkWarmup");
        java.util.List<java.util.Map<String, Object>> list = new ArrayList<>();
        for (BulkWarmupEntry e : entries) {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("key", e.key); m.put("value", e.value);
            if (e.ttl > 0) m.put("ttl", e.ttl);
            list.add(m);
        }
        JsonNode r = apiRequest("POST", url + "/warm", java.util.Map.of("entries", list));
        return new BulkWarmupResult(r.path("warmed").asInt(), r.path("skipped").asInt(), r.path("duration_ms").asInt());
    }

    // ── W – llmProxyStats ─────────────────────────────────────────────────────

    /** LLM cache proxy statistics (W). Requires {@code llmProxyUrl}. */
    public LlmProxyStats llmProxyStats() {
        if (llmProxyUrl == null) throw new CachlyException("llmProxyStats() requires llmProxyUrl.");
        JsonNode r = apiRequest("GET", llmProxyUrl + "/stats", null);
        return new LlmProxyStats(r.path("total_requests").asInt(), r.path("cache_hits").asInt(),
                r.path("cache_misses").asInt(), r.path("estimated_saved_usd").asDouble(),
                r.path("avg_latency_ms_cached").asDouble(), r.path("avg_latency_ms_uncached").asDouble());
    }

    // ── Builder ───────────────────────────────────────────────────────────────

    /**
     * Fluent builder for constructing a {@link CachlyClient} with all optional URLs.
     *
     * <pre>{@code
     * CachlyClient client = CachlyClient.builder(System.getenv("CACHLY_URL"))
     *     .vectorUrl(System.getenv("CACHLY_VECTOR_URL"))
     *     .batchUrl(System.getenv("CACHLY_BATCH_URL"))
     *     .pubsubUrl(System.getenv("CACHLY_PUBSUB_URL"))
     *     .workflowUrl(System.getenv("CACHLY_WORKFLOW_URL"))
     *     .build();
     * }</pre>
     */
    public static Builder builder(String url) { return new Builder(url); }

    public static final class Builder {
        private final String url;
        private String vectorUrl;
        private String batchUrl;
        private String pubsubUrl;
        private String workflowUrl;
        private String llmProxyUrl;
        private String edgeUrl;
        private String edgeApiUrl;
        private Builder(String url) { this.url = url; }
        public Builder vectorUrl(String v)   { this.vectorUrl   = v; return this; }
        public Builder batchUrl(String v)    { this.batchUrl    = v; return this; }
        public Builder pubsubUrl(String v)   { this.pubsubUrl   = v; return this; }
        public Builder workflowUrl(String v) { this.workflowUrl = v; return this; }
        public Builder llmProxyUrl(String v) { this.llmProxyUrl = v; return this; }
        /** Set Edge Worker URL for semantic search reads (sub-1ms latency). */
        public Builder edgeUrl(String v)     { this.edgeUrl     = v; return this; }
        /** Set Edge Cache Management API URL for config, purge, stats. */
        public Builder edgeApiUrl(String v)  { this.edgeApiUrl  = v; return this; }
        public CachlyClient build() {
            return new CachlyClient(new JedisPooled(URI.create(url)),
                    vectorUrl, batchUrl, pubsubUrl, workflowUrl, llmProxyUrl, edgeUrl, edgeApiUrl);
        }
    }

    // ── Advanced ─────────────────────────────────────────────────────────────

    /** Direct access to the underlying Jedis client for advanced operations. */
    public UnifiedJedis raw() { return jedis; }

    @Override
    public void close() { jedis.close(); }
}
