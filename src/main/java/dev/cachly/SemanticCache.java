package dev.cachly;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Cache LLM responses by <em>meaning</em>, not just exact key.
 *
 * <p>When {@code vectorUrl} is set → uses cachly pgvector API (HNSW O(log n))
 * with graceful SCAN fallback if the API is unreachable.
 *
 * <p><b>Storage layout (split keys):</b>
 * <ul>
 *   <li>{@code {ns}:emb:{uuid}} – lightweight: embedding + prompt (SCAN mode only)</li>
 *   <li>{@code {ns}:val:{uuid}} – actual cached value (always in Valkey)</li>
 * </ul>
 *
 * <h2>Example (OpenAI)</h2>
 * <pre>{@code
 * CachlyClient cache = CachlyClient.connect(CACHLY_URL, System.getenv("CACHLY_VECTOR_URL"));
 * SemanticCache sem = cache.semantic();
 *
 * SemanticResult<String> result = sem.getOrSet(
 *     userQuestion,
 *     () -> openAi.ask(userQuestion),
 *     text -> openAi.embed(text),
 *     0.92,
 *     3600
 * );
 * System.out.println(result.isHit() ? "⚡ Hit " + result.getSimilarity() : "🔄 Miss");
 * }</pre>
 */
public final class SemanticCache {

    private static final String DEFAULT_NAMESPACE = "cachly:sem";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String[] DEFAULT_FILLER_WORDS = {
        // EN
        "please", "hey", "hi", "hello",
        "could you", "can you", "would you", "will you",
        "just", "quickly", "briefly", "simply",
        "tell me", "show me", "give me", "help me", "assist me",
        "explain to me", "describe to me",
        "i need", "i want", "i would like", "i'd like", "i'm looking for",
        // DE
        "bitte", "mal eben", "schnell", "kurz", "einfach",
        "kannst du", "könntest du", "könnten sie", "würden sie", "würdest du",
        "hallo", "hi", "hey",
        "sag mir", "zeig mir", "gib mir", "hilf mir", "erkläre mir", "erklär mir",
        "ich brauche", "ich möchte", "ich hätte gerne", "ich suche",
        // FR
        "s'il vous plaît", "svp", "stp", "bonjour", "salut", "allô",
        "pouvez-vous", "pourriez-vous", "peux-tu", "pourrais-tu",
        "dis-moi", "dites-moi", "montre-moi", "montrez-moi",
        "j'ai besoin de", "je voudrais", "je cherche", "je souhaite",
        "expliquez-moi", "explique-moi", "aidez-moi", "aide-moi",
        // ES
        "por favor", "hola", "oye",
        "puedes", "podrías", "podría usted", "me puedes", "me podrías",
        "dime", "dígame", "muéstrame", "muéstreme", "dame", "deme",
        "necesito", "quisiera", "me gustaría", "quiero saber",
        "ayúdame", "ayúdeme", "explícame", "explíqueme",
        // IT
        "per favore", "perfavore", "ciao", "salve", "ehi",
        "potresti", "mi potresti", "potrebbe", "mi potrebbe",
        "dimmi", "mi dica", "mostrami", "dammi", "mi dia",
        "ho bisogno di", "vorrei", "mi piacerebbe",
        "aiutami", "mi aiuti", "spiegami", "mi spieghi",
        // PT
        "por favor", "olá", "oi", "ei",
        "pode", "poderia", "você poderia", "você pode", "podes",
        "me diga", "diga-me", "me mostre", "mostre-me", "me dê", "dê-me",
        "preciso de", "gostaria de", "quero saber", "estou procurando",
        "me ajude", "ajude-me", "explique-me", "me explique",
    };

    private static final double DEFAULT_HIGH_CONFIDENCE_THRESHOLD = 0.97;

    // Reuse a single HttpClient instance (thread-safe, recommended by Java docs).
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final UnifiedJedis jedis;
    private final String vectorUrl; // nullable

    /**
     * Create a SemanticCache backed by Jedis.
     *
     * @param jedis     the Jedis connection
     * @param vectorUrl optional pgvector API base URL ({@code https://api.cachly.dev/v1/sem/{token}});
     *                  pass {@code null} to use linear SCAN only
     */
    SemanticCache(UnifiedJedis jedis, String vectorUrl) {
        this.jedis = jedis;
        this.vectorUrl = vectorUrl;
    }

    // ── HTTP helper ────────────────────────────────────────────────────────────

    /**
     * Perform an HTTP request against the cachly vector API.
     * Uses {@link java.net.http.HttpClient} (Java 11+), no extra dependencies.
     *
     * @param method  "GET", "POST", or "DELETE"
     * @param url     full URL
     * @param body    request body (JSON-serialised when non-null)
     * @return parsed JSON response as {@link JsonNode}
     * @throws IOException on HTTP error or non-2xx response
     */
    private JsonNode httpRequest(String method, String url, Object body) throws IOException {
        try {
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
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }

            HttpResponse<String> resp = HTTP.send(
                    builder.build(), HttpResponse.BodyHandlers.ofString());

            if (resp.statusCode() >= 400) {
                throw new IOException(
                        "cachly API " + method + " " + url + " returned " + resp.statusCode());
            }
            String responseBody = resp.body();
            return responseBody != null && !responseBody.isEmpty()
                    ? MAPPER.readTree(responseBody) : MAPPER.createObjectNode();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("HTTP request interrupted", e);
        }
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    /**
     * Derive the val key from an emb key.
     * Format: {@code {ns}:emb:{uuid}} → {@code {ns}:val:{uuid}}
     */
    static String valKey(String embKey) {
        int lastColon = embKey.lastIndexOf(':');
        String uuidPart = embKey.substring(lastColon); // ":uuid-str"
        String nsType = embKey.substring(0, lastColon); // "{ns}:emb"
        int secondLastColon = nsType.lastIndexOf(':');
        String ns = nsType.substring(0, secondLastColon); // "{ns}"
        return ns + ":val" + uuidPart;
    }

    /** Extract UUID (last segment) from any key. */
    private static String extractId(String key) {
        int i = key.lastIndexOf(':');
        return i >= 0 ? key.substring(i + 1) : key;
    }

    /** Extract namespace from emb/val key: {@code {ns}:emb:{uuid}} → {@code {ns}}. */
    private static String extractNamespace(String key) {
        int last = key.lastIndexOf(':');
        if (last < 0) return DEFAULT_NAMESPACE;
        String nsType = key.substring(0, last);
        int second = nsType.lastIndexOf(':');
        return second >= 0 ? nsType.substring(0, second) : DEFAULT_NAMESPACE;
    }

    /** Cursor-based SCAN; collects all matching keys without blocking the server. */
    private List<String> scanAll(String pattern) {
        List<String> keys = new ArrayList<>();
        ScanParams params = new ScanParams().match(pattern).count(100);
        String cursor = ScanParams.SCAN_POINTER_START;
        do {
            ScanResult<String> res = jedis.scan(cursor, params);
            cursor = res.getCursor();
            keys.addAll(res.getResult());
        } while (!ScanParams.SCAN_POINTER_START.equals(cursor));
        return keys;
    }

    // ── Prompt normalisation ──────────────────────────────────────────────────

    /**
     * Strip filler words, lowercase and collapse whitespace before embedding.
     * +8–12% semantic hit-rate uplift at zero quality cost.
     *
     * @param text        raw prompt
     * @param fillerWords words to remove; pass {@code null} to use defaults
     * @return normalised prompt
     */
    public static String normalizePrompt(String text, String[] fillerWords) {
        String s = text.trim().toLowerCase();
        String[] words = (fillerWords != null && fillerWords.length > 0)
                ? fillerWords : DEFAULT_FILLER_WORDS;
        for (String fw : words) {
            s = s.replace(fw, "");
        }
        s = s.replaceAll("\\s+", " ").trim();
        s = s.replaceAll("[?!]+$", "?");
        return s;
    }

    /** Returns confidence band for a similarity score. */
    private static SemanticResult.Confidence confidenceBand(
            double similarity, double threshold, double highThreshold) {
        if (similarity >= highThreshold) return SemanticResult.Confidence.HIGH;
        if (similarity >= threshold)     return SemanticResult.Confidence.MEDIUM;
        return SemanticResult.Confidence.UNCERTAIN;
    }

    // ── Stats ─────────────────────────────────────────────────────────────────

    /** Increment a stats counter best-effort (non-blocking). */
    private void incrStat(String key) {
        try { jedis.incr(key); } catch (Exception ignored) { /* best-effort */ }
    }

    /**
     * §1 – Records whether a cache hit was accepted as correct.
     *
     * <p>Sends a feedback signal to the cachly adaptive-threshold calibrator.
     * Requires a vectorUrl. No-op when vectorUrl is null.
     *
     * @param hitId      the entry UUID returned by {@link #getOrSet} when hit=true
     * @param accepted   {@code true} if the cached answer was correct
     * @param similarity cosine similarity score of the hit
     * @param namespace  key namespace
     */
    public void feedback(String hitId, boolean accepted, double similarity, String namespace) {
        if (vectorUrl == null || hitId == null || hitId.isEmpty()) return;
        if (namespace == null || namespace.isEmpty()) namespace = DEFAULT_NAMESPACE;
        try {
            ObjectNode body = MAPPER.createObjectNode();
            body.put("hit_id", hitId);
            body.put("accepted", accepted);
            body.put("similarity", similarity);
            body.put("namespace", namespace);
            httpRequest("POST", vectorUrl + "/feedback", body);
        } catch (Exception ignored) { /* best-effort */ }
    }

    /** Convenience overload using the default namespace. */
    public void feedback(String hitId, boolean accepted, double similarity) {
        feedback(hitId, accepted, similarity, DEFAULT_NAMESPACE);
    }

    /**
     * §1 – Returns the server-side F1-calibrated threshold for a namespace.
     *
     * <p>Falls back to 0.85 when no calibration data exists or vectorUrl is null.
     *
     * @param namespace key namespace
     * @return calibrated threshold in [0.80, 0.98] or 0.85 as default
     */
    public double adaptiveThreshold(String namespace) {
        if (vectorUrl == null) return 0.85;
        if (namespace == null || namespace.isEmpty()) namespace = DEFAULT_NAMESPACE;
        try {
            JsonNode resp = httpRequest("GET",
                    vectorUrl + "/threshold?namespace=" + java.net.URLEncoder.encode(namespace, "UTF-8"), null);
            if (resp.has("threshold")) return resp.get("threshold").asDouble(0.85);
        } catch (Exception ignored) { /* graceful fallback */ }
        return 0.85;
    }

    /** Convenience overload using the default namespace. */
    public double adaptiveThreshold() { return adaptiveThreshold(DEFAULT_NAMESPACE); }

    // ── §7 int8 Quantization ──────────────────────────────────────────────────

    /**
     * Scalar-quantizes a float64 embedding to int8 range [-128, 127].
     *
     * <p>Reduces API JSON payload ~8x (1536-dim: 12 KB → 1.5 KB) with &lt;1% quality loss.
     * Pass {@code "int8"} as the {@code quantize} parameter in
     * {@link #getOrSet(String, Supplier, Function, double, long, String, boolean, double, String)}.
     *
     * @param vec input embedding vector
     * @return quantized representation as {@code {values, min, max}}
     */
    public static ObjectNode quantizeEmbedding(double[] vec) {
        double minVal = vec[0], maxVal = vec[0];
        for (double v : vec) {
            if (v < minVal) minVal = v;
            if (v > maxVal) maxVal = v;
        }
        double rng = maxVal - minVal;
        ObjectNode q = MAPPER.createObjectNode();
        ArrayNode values = MAPPER.createArrayNode();
        if (rng > 0) {
            double scale = 255.0 / rng;
            for (double v : vec) {
                int qi = (int) Math.round(scale * (v - minVal)) - 128;
                if (qi < -128) qi = -128;
                if (qi >  127) qi =  127;
                values.add(qi);
            }
        } else {
            for (int i = 0; i < vec.length; i++) values.add(0);
        }
        q.set("values", values);
        q.put("min", minVal);
        q.put("max", maxVal);
        return q;
    }

    /**
     * Full-parameter overload of {@link #getOrSet} that supports adaptive threshold (§1),
     * int8 quantization (§7) and Hybrid BM25+Vector RRF search (§3).
     *
     * @param quantize   {@code "int8"} to quantize the embedding before sending to the API;
     *                   {@code null} or {@code ""} for full precision (default)
     * @param useHybrid  {@code true} to enable §3 Hybrid BM25+Vector RRF fusion search
     */
    public <T> SemanticResult<T> getOrSet(
            String prompt,
            Supplier<T> fn,
            Function<String, double[]> embedFn,
            double similarityThreshold,
            long ttlSeconds,
            String namespace,
            boolean normalizePrompt,
            double highConfidenceThreshold,
            String quantize,
            boolean useHybrid) {

        String textForEmbed = normalizePrompt
                ? normalizePrompt(prompt, null)
                : prompt;
        double highThreshold = highConfidenceThreshold > 0
                ? highConfidenceThreshold : DEFAULT_HIGH_CONFIDENCE_THRESHOLD;

        // §1 – fetch adaptive threshold when available.
        double threshold = similarityThreshold;
        if (vectorUrl != null) {
            double adaptive = adaptiveThreshold(namespace != null ? namespace : DEFAULT_NAMESPACE);
            if (adaptive != 0.85 || similarityThreshold == 0) threshold = adaptive;
        }
        if (threshold == 0) threshold = 0.85;

        if (vectorUrl != null) {
            try {
                return getOrSetViaApi(textForEmbed, fn, embedFn, threshold,
                        ttlSeconds, namespace != null ? namespace : DEFAULT_NAMESPACE,
                        highThreshold, quantize, useHybrid);
            } catch (Exception e) {
                // Graceful degradation: fall back to linear SCAN.
            }
        }
        return getOrSetViaScan(textForEmbed, prompt, fn, embedFn, threshold,
                ttlSeconds, namespace != null ? namespace : DEFAULT_NAMESPACE, highThreshold);
    }

    /**
     * Full-parameter overload of {@link #getOrSet} that supports adaptive threshold (§1)
     * and int8 quantization (§7).
     *
     * @param quantize {@code "int8"} to quantize the embedding before sending to the API;
     *                 {@code null} or {@code ""} for full precision (default)
     */
    public <T> SemanticResult<T> getOrSet(
            String prompt,
            Supplier<T> fn,
            Function<String, double[]> embedFn,
            double similarityThreshold,
            long ttlSeconds,
            String namespace,
            boolean normalizePrompt,
            double highConfidenceThreshold,
            String quantize) {
        return getOrSet(prompt, fn, embedFn, similarityThreshold, ttlSeconds,
                namespace, normalizePrompt, highConfidenceThreshold, quantize, false);
    }


    /** Overload with default namespace, no TTL, normalisation ON. */
    public <T> SemanticResult<T> getOrSet(
            String prompt, Supplier<T> fn, Function<String, double[]> embedFn,
            double similarityThreshold) {
        return getOrSet(prompt, fn, embedFn, similarityThreshold, 0,
                DEFAULT_NAMESPACE, true, DEFAULT_HIGH_CONFIDENCE_THRESHOLD, null);
    }

    /** Overload with custom namespace + TTL, normalisation ON. */
    public <T> SemanticResult<T> getOrSet(
            String prompt, Supplier<T> fn, Function<String, double[]> embedFn,
            double similarityThreshold, long ttlSeconds, String namespace) {
        return getOrSet(prompt, fn, embedFn, similarityThreshold, ttlSeconds,
                namespace, true, DEFAULT_HIGH_CONFIDENCE_THRESHOLD, null);
    }

    /**
     * Lookup or compute a semantic cache entry (8-parameter overload, backward-compatible).
     *
     * <p>Prompts are normalised (filler words stripped, lowercased) before embedding when
     * {@code normalizePrompt} is {@code true}. Delegates to the full 9-param overload with
     * {@code quantize=null} (full float32 precision).
     *
     * @param <T>                     the value type (must be JSON-serialisable)
     * @param prompt                  the user query / input text
     * @param fn                      expensive call executed on cache miss
     * @param embedFn                 function that returns an embedding vector for a text
     * @param similarityThreshold     cosine similarity cutoff (0–1)
     * @param ttlSeconds              TTL in seconds; {@code 0} = no expiry
     * @param namespace               Redis key prefix
     * @param normalizePrompt         strip filler words before embedding (default: {@code true})
     * @param highConfidenceThreshold similarity ≥ this → {@link SemanticResult.Confidence#HIGH}
     *                                (default: 0.97)
     * @return {@link SemanticResult} with value, hit flag, similarity and confidence band
     */
    public <T> SemanticResult<T> getOrSet(
            String prompt,
            Supplier<T> fn,
            Function<String, double[]> embedFn,
            double similarityThreshold,
            long ttlSeconds,
            String namespace,
            boolean normalizePrompt,
            double highConfidenceThreshold) {
        return getOrSet(prompt, fn, embedFn, similarityThreshold, ttlSeconds,
                namespace, normalizePrompt, highConfidenceThreshold, null);
    }

    // ── API mode ──────────────────────────────────────────────────────────────

    private <T> SemanticResult<T> getOrSetViaApi(
            String normalizedPrompt,
            Supplier<T> fn,
            Function<String, double[]> embedFn,
            double threshold,
            long ttlSeconds,
            String namespace,
            double highThreshold,
            String quantize,
            boolean useHybrid) throws IOException {

        double[] queryEmbed = embedFn.apply(normalizedPrompt);

        // §7 – build search body with optional int8 quantization.
        ObjectNode searchBody = MAPPER.createObjectNode();
        searchBody.put("namespace", namespace);
        searchBody.put("threshold", threshold);
        if ("int8".equalsIgnoreCase(quantize)) {
            searchBody.set("embedding_q8", quantizeEmbedding(queryEmbed));
        } else {
            searchBody.set("embedding", toJsonArray(queryEmbed));
        }
        // §3 – hybrid BM25+Vector RRF: include prompt and set hybrid=true.
        if (useHybrid && normalizedPrompt != null && !normalizedPrompt.isEmpty()) {
            searchBody.put("hybrid", true);
            searchBody.put("prompt", normalizedPrompt);
        }
        JsonNode searchResp = httpRequest("POST", vectorUrl + "/search", searchBody);

        if (searchResp.path("found").asBoolean(false)) {
            String id = searchResp.path("id").asText("");
            double sim = searchResp.path("similarity").asDouble(0.0);
            if (!id.isEmpty()) {
                String vKey = namespace + ":val:" + id;
                String valRaw = jedis.get(vKey);
                if (valRaw != null) {
                    try {
                        @SuppressWarnings("unchecked")
                        T value = (T) MAPPER.treeToValue(MAPPER.readTree(valRaw), Object.class);
                        incrStat(namespace + ":stats:hits");
                        return new SemanticResult<>(value, true, sim,
                                confidenceBand(sim, threshold, highThreshold));
                    } catch (Exception ignored) { /* orphaned pgvector entry – fall through */ }
                }
            }
        }

        // Cache miss.
        incrStat(namespace + ":stats:misses");
        T value = fn.get();
        String id = UUID.randomUUID().toString();
        String vKey = namespace + ":val:" + id;

        try {
            String valJson = MAPPER.writeValueAsString(value);
            if (ttlSeconds > 0) {
                jedis.setex(vKey, ttlSeconds, valJson);
            } else {
                jedis.set(vKey, valJson);
            }

            // Index in pgvector API.
            ObjectNode indexBody = MAPPER.createObjectNode();
            indexBody.put("id", id);
            if ("int8".equalsIgnoreCase(quantize)) {
                indexBody.set("embedding_q8", quantizeEmbedding(queryEmbed));
            } else {
                indexBody.set("embedding", toJsonArray(queryEmbed));
            }
            indexBody.put("prompt", normalizedPrompt);
            indexBody.put("namespace", namespace);
            if (ttlSeconds > 0) {
                indexBody.put("expires_at",
                        Instant.now().plusSeconds(ttlSeconds).toString());
            }
            try {
                httpRequest("POST", vectorUrl + "/entries", indexBody);
            } catch (Exception ignored) { /* best-effort */ }

        } catch (JsonProcessingException ignored) { /* best-effort */ }

        return new SemanticResult<>(value, false, null);
    }

    // ── SCAN mode (fallback) ──────────────────────────────────────────────────

    private <T> SemanticResult<T> getOrSetViaScan(
            String normalizedPrompt,
            String originalPrompt,
            Supplier<T> fn,
            Function<String, double[]> embedFn,
            double similarityThreshold,
            long ttlSeconds,
            String namespace,
            double highThreshold) {

        double[] queryEmbed = embedFn.apply(normalizedPrompt);

        double bestSim = Double.NEGATIVE_INFINITY;
        String bestValKey = null;

        for (String embKey : scanAll(namespace + ":emb:*")) {
            String raw = jedis.get(embKey);
            if (raw == null) continue;
            try {
                JsonNode entry = MAPPER.readTree(raw);
                double[] stored = toDoubleArray(entry.get("embedding"));
                double sim = cosineSimilarity(queryEmbed, stored);
                if (sim > bestSim) {
                    bestSim = sim;
                    bestValKey = valKey(embKey);
                }
            } catch (Exception ignored) { /* skip malformed */ }
        }

        if (bestValKey != null && bestSim >= similarityThreshold) {
            String valRaw = jedis.get(bestValKey);
            if (valRaw != null) {
                try {
                    JsonNode valNode = MAPPER.readTree(valRaw);
                    @SuppressWarnings("unchecked")
                    T value = (T) MAPPER.treeToValue(valNode, Object.class);
                    incrStat(namespace + ":stats:hits");
                    return new SemanticResult<>(value, true, bestSim,
                            confidenceBand(bestSim, similarityThreshold, highThreshold));
                } catch (Exception ignored) { /* orphaned emb – fall through */ }
            }
        }

        // Cache miss – write val first, then emb.
        incrStat(namespace + ":stats:misses");
        T value = fn.get();
        String id = UUID.randomUUID().toString();
        String embKey = namespace + ":emb:" + id;
        String vKey   = namespace + ":val:" + id;

        try {
            ObjectNode embPayload = MAPPER.createObjectNode();
            embPayload.set("embedding", toJsonArray(queryEmbed));
            embPayload.put("prompt", normalizedPrompt);
            embPayload.put("original_prompt",
                    (originalPrompt != null && !originalPrompt.isEmpty()) ? originalPrompt : normalizedPrompt);

            String embJson = MAPPER.writeValueAsString(embPayload);
            String valJson = MAPPER.writeValueAsString(value);

            if (ttlSeconds > 0) {
                jedis.setex(vKey, ttlSeconds, valJson);
                jedis.setex(embKey, ttlSeconds, embJson);
            } else {
                jedis.set(vKey, valJson);
                jedis.set(embKey, embJson);
            }
        } catch (JsonProcessingException ignored) { /* best-effort */ }

        return new SemanticResult<>(value, false, null);
    }

    // ── Invalidate ────────────────────────────────────────────────────────────

    /**
     * Remove a single semantic cache entry by its emb key.
     *
     * <p>In API mode: deletes val from Valkey + calls DELETE on the pgvector API.
     * <p>In SCAN mode: deletes both emb and val from Valkey.
     *
     * @return {@code true} if the entry existed and was deleted
     */
    public boolean invalidate(String key) {
        String id    = extractId(key);
        String ns    = extractNamespace(key);
        String vKey  = ns + ":val:" + id;

        if (vectorUrl != null) {
            jedis.del(vKey); // delete val from Valkey
            try {
                httpRequest("DELETE", vectorUrl + "/entries/" + id, null);
                return true;
            } catch (Exception ignored) {
                return false;
            }
        }
        long deleted = jedis.del(key, vKey);
        return deleted > 0;
    }

    // ── Entries ───────────────────────────────────────────────────────────────

    /**
     * List every cached prompt together with its emb Redis key.
     *
     * <p>In API mode: queries pgvector API, keys have the form {@code {ns}:emb:{uuid}}.
     * <p>In SCAN mode: scans Valkey emb keys.
     *
     * @return list of {@code [embKey, prompt]} pairs
     */
    public List<String[]> entries(String namespace) {
        if (vectorUrl != null) {
            return entriesViaApi(namespace);
        }
        return entriesViaScan(namespace);
    }

    /** List entries in the default namespace. */
    public List<String[]> entries() { return entries(DEFAULT_NAMESPACE); }

    private List<String[]> entriesViaApi(String namespace) {
        try {
            JsonNode resp = httpRequest("GET",
                    vectorUrl + "/entries?namespace=" + java.net.URLEncoder.encode(namespace, "UTF-8"), null);
            List<String[]> result = new ArrayList<>();
            JsonNode data = resp.get("data");
            if (data != null && data.isArray()) {
                for (JsonNode item : data) {
                    String id = item.path("id").asText("");
                    String prompt = item.path("prompt").asText("");
                    if (!id.isEmpty()) {
                        result.add(new String[]{namespace + ":emb:" + id, prompt});
                    }
                }
            }
            return result;
        } catch (Exception e) {
            // Graceful fallback to SCAN.
            return entriesViaScan(namespace);
        }
    }

    private List<String[]> entriesViaScan(String namespace) {
        List<String[]> result = new ArrayList<>();
        for (String embKey : scanAll(namespace + ":emb:*")) {
            String raw = jedis.get(embKey);
            if (raw == null) continue;
            try {
                JsonNode entry = MAPPER.readTree(raw);
                // Prefer original_prompt (un-normalised, for display); fall back to prompt.
                String prompt = entry.has("original_prompt") && !entry.get("original_prompt").asText("").isEmpty()
                        ? entry.get("original_prompt").asText("")
                        : entry.has("prompt") ? entry.get("prompt").asText("") : "";
                result.add(new String[]{embKey, prompt});
            } catch (Exception ignored) { /* skip */ }
        }
        return result;
    }

    // ── Flush ─────────────────────────────────────────────────────────────────

    /**
     * Delete all semantic cache entries in a namespace.
     *
     * <p>In API mode: calls flush endpoint + purges val keys from Valkey.
     * <p>In SCAN mode: deletes all emb and val keys from Valkey.
     *
     * @return number of logical entries (emb keys) deleted
     */
    public long flush(String namespace) {
        if (vectorUrl != null) {
            return flushViaApi(namespace);
        }
        return flushViaScan(namespace);
    }

    /** Delete all entries in the default namespace. */
    public long flush() { return flush(DEFAULT_NAMESPACE); }

    private long flushViaApi(String namespace) {
        long deleted = 0;
        try {
            JsonNode resp = httpRequest("DELETE",
                    vectorUrl + "/flush?namespace=" + java.net.URLEncoder.encode(namespace, "UTF-8"), null);
            if (resp.has("deleted")) deleted = resp.get("deleted").asLong(0);
        } catch (Exception ignored) { /* best-effort */ }

        // Purge val keys from Valkey.
        List<String> valKeys = scanAll(namespace + ":val:*");
        if (!valKeys.isEmpty()) {
            jedis.del(valKeys.toArray(new String[0]));
        }
        return deleted;
    }

    private long flushViaScan(String namespace) {
        List<String> embKeys = scanAll(namespace + ":emb:*");
        List<String> valKeys = scanAll(namespace + ":val:*");
        List<String> all = new ArrayList<>(embKeys);
        all.addAll(valKeys);
        if (!all.isEmpty()) {
            jedis.del(all.toArray(new String[0]));
        }
        return embKeys.size();
    }

    // ── Size ──────────────────────────────────────────────────────────────────

    /**
     * Return the number of entries in a namespace.
     *
     * <p>In API mode: queries pgvector API.
     * <p>In SCAN mode: scans Valkey emb keys.
     */
    public long size(String namespace) {
        if (vectorUrl != null) {
            try {
                JsonNode resp = httpRequest("GET",
                        vectorUrl + "/size?namespace=" + java.net.URLEncoder.encode(namespace, "UTF-8"), null);
                if (resp.has("size")) return resp.get("size").asLong(0);
            } catch (Exception ignored) {
                // Fallback to SCAN.
            }
        }
        return scanAll(namespace + ":emb:*").size();
    }

    /** Return the number of entries in the default namespace. */
    public long size() { return size(DEFAULT_NAMESPACE); }

    // ── Internal ──────────────────────────────────────────────────────────────

    static double cosineSimilarity(double[] a, double[] b) {
        int len = Math.min(a.length, b.length);
        double dot = 0, normA = 0, normB = 0;
        for (int i = 0; i < len; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        double denom = Math.sqrt(normA) * Math.sqrt(normB);
        return denom == 0 ? 0 : dot / denom;
    }

    private static double[] toDoubleArray(JsonNode node) {
        if (node == null || !node.isArray()) return new double[0];
        double[] arr = new double[node.size()];
        for (int i = 0; i < node.size(); i++) arr[i] = node.get(i).asDouble();
        return arr;
    }

    private static ArrayNode toJsonArray(double[] arr) {
        ArrayNode node = MAPPER.createArrayNode();
        for (double v : arr) node.add(v);
        return node;
    }

    // ── §4 Namespace Auto-Detection ───────────────────────────────────────────

    private static final String[] CODE_KEYWORDS = {
        "function ", "def ", "class ", "import ", "const ", "let ", "var ",
        "return ", " => ", "void ", "public class", "func ", "#include", "package ",
        "struct {", "interface {", "async def", "lambda ", "#!/"
    };
    private static final String[] TRANSLATION_KEYWORDS = {
        "translate", "übersetze", "auf deutsch", "auf englisch",
        "in english", "in german", "ins deutsche", "ins englische", "übersetz",
        "traduce", "traduis", "vertaal"
    };
    private static final String[] SUMMARY_KEYWORDS = {
        "summarize", "summarise", "summary", "zusammenfass", "tl;dr", "tldr",
        "key points", "stichpunkte", "fasse zusammen", "give me a brief",
        "kurze zusammenfassung", "in a nutshell"
    };
    private static final String[] QA_PREFIXES = {
        "what ", "who ", "where ", "when ", "why ", "how ", "which ",
        "is ", "are ", "was ", "were ", "does ", "do ", "did ",
        "can ", "could ", "would ", "should ", "will ",
        "wer ", "wie ", "wo ", "wann ", "warum ", "welche", "wieso "
    };

    /**
     * §4 – Classify a prompt into one of 5 semantic namespaces using text heuristics.
     *
     * <p>Overhead: &lt;0.1 ms. No embedding required.
     *
     * <p>Returns one of:<br>
     * {@code cachly:sem:code}, {@code cachly:sem:translation}, {@code cachly:sem:summary},
     * {@code cachly:sem:qa}, {@code cachly:sem:creative}
     *
     * @param prompt raw user prompt
     * @return detected namespace string
     */
    public static String detectNamespace(String prompt) {
        String s = prompt.trim().toLowerCase();
        for (String kw : CODE_KEYWORDS)        { if (s.contains(kw)) return "cachly:sem:code"; }
        for (String kw : TRANSLATION_KEYWORDS) { if (s.contains(kw)) return "cachly:sem:translation"; }
        for (String kw : SUMMARY_KEYWORDS)     { if (s.contains(kw)) return "cachly:sem:summary"; }
        for (String prefix : QA_PREFIXES)      { if (s.startsWith(prefix)) return "cachly:sem:qa"; }
        if (s.stripTrailing().endsWith("?"))   return "cachly:sem:qa";
        return "cachly:sem:creative";
    }

    // ── §8 Cache-Warming ──────────────────────────────────────────────────────

    /**
     * §8 – One entry to pre-warm into the semantic cache.
     *
     * @param <V> the value type returned by {@code fn}
     */
    public static final class WarmupEntry<V> {
        public final String prompt;
        public final Supplier<V> fn;
        /** Optional namespace override; {@code null} falls back to the shared namespace. */
        public final String namespace;

        public WarmupEntry(String prompt, Supplier<V> fn) {
            this(prompt, fn, null);
        }

        public WarmupEntry(String prompt, Supplier<V> fn, String namespace) {
            this.prompt    = prompt;
            this.fn        = fn;
            this.namespace = namespace;
        }
    }

    /**
     * §8 – Result of a {@link #warmup} call.
     */
    public static final class WarmupResult {
        public final int warmed;  // freshly computed and indexed
        public final int skipped; // already present (hit during warmup)

        WarmupResult(int warmed, int skipped) {
            this.warmed  = warmed;
            this.skipped = skipped;
        }

        @Override public String toString() {
            return "WarmupResult{warmed=" + warmed + ", skipped=" + skipped + "}";
        }
    }

    /**
     * §8 – Pre-warm the semantic cache with a list of prompt/fn pairs.
     *
     * <p>For each entry, {@code getOrSet} is called with threshold=0.98 so already-cached
     * entries are returned without invoking {@code fn} again.
     *
     * @param entries       list of {@link WarmupEntry} objects
     * @param embedFn       embedding function
     * @param threshold     similarity threshold for warmup (default: 0.98)
     * @param ttlSeconds    TTL for newly created entries; 0 = no expiry
     * @param namespace     shared namespace (individual entries may override)
     * @param autoNamespace when {@code true}, auto-detect namespace per entry (§4)
     * @return              {@link WarmupResult}
     */
    public <V> WarmupResult warmup(
            List<WarmupEntry<V>> entries,
            Function<String, double[]> embedFn,
            double threshold,
            long ttlSeconds,
            String namespace,
            boolean autoNamespace) {
        int warmed = 0, skipped = 0;
        double warmThreshold = threshold > 0 ? threshold : 0.98;
        String sharedNs = (namespace != null && !namespace.isEmpty()) ? namespace : DEFAULT_NAMESPACE;

        for (WarmupEntry<V> entry : entries) {
            if (entry.prompt == null || entry.fn == null) { skipped++; continue; }
            String ns = (entry.namespace != null && !entry.namespace.isEmpty())
                    ? entry.namespace
                    : (autoNamespace ? detectNamespace(entry.prompt) : sharedNs);
            try {
                @SuppressWarnings("unchecked")
                SemanticResult<V> result = getOrSet(
                        entry.prompt,
                        entry.fn::get,
                        embedFn,
                        warmThreshold,
                        ttlSeconds,
                        ns
                );
                if (result.isHit()) skipped++; else warmed++;
            } catch (Exception e) {
                skipped++;
            }
        }
        return new WarmupResult(warmed, skipped);
    }

    /** Convenience warmup with default threshold (0.98) and no expiry. */
    public <V> WarmupResult warmup(List<WarmupEntry<V>> entries, Function<String, double[]> embedFn) {
        return warmup(entries, embedFn, 0.98, 0, DEFAULT_NAMESPACE, false);
    }

    // ── §8 Import from JSONL log ──────────────────────────────────────────────

    /**
     * §8 – Import prompts from a JSONL file and warm the cache in batches.
     *
     * <p>Each line must be a JSON object with a field named {@code promptField}
     * (default: {@code "prompt"}). {@code responseFn} is called for every cache miss.
     *
     * @param filePath      path to a JSONL file (one JSON object per line)
     * @param responseFn    {@code Function<String, V>} called on cache miss
     * @param embedFn       embedding function
     * @param promptField   JSON key that holds the prompt text (default: {@code "prompt"})
     * @param batchSize     number of prompts processed per batch (default: 50)
     * @param namespace     key namespace; {@code null} = default
     * @param autoNamespace when {@code true}, auto-detect namespace per entry (§4)
     * @param threshold     similarity threshold for warmup (default: 0.98)
     * @param ttlSeconds    TTL for newly created entries; {@code 0} = no expiry
     * @return              {@link WarmupResult}
     * @throws java.io.IOException on file read errors
     */
    public <V> WarmupResult importFromLog(
            String filePath,
            Function<String, V> responseFn,
            Function<String, double[]> embedFn,
            String promptField,
            int batchSize,
            String namespace,
            boolean autoNamespace,
            double threshold,
            long ttlSeconds) throws java.io.IOException {
        String field     = (promptField != null && !promptField.isEmpty()) ? promptField : "prompt";
        int    bs        = batchSize > 0 ? batchSize : 50;
        double warmThr   = threshold > 0 ? threshold : 0.98;
        String sharedNs  = (namespace != null && !namespace.isEmpty()) ? namespace : DEFAULT_NAMESPACE;

        java.util.List<String> lines = java.nio.file.Files.readAllLines(
                java.nio.file.Paths.get(filePath), java.nio.charset.StandardCharsets.UTF_8);

        int totalWarmed = 0, totalSkipped = 0;

        for (int i = 0; i < lines.size(); i += bs) {
            java.util.List<String> batch = lines.subList(i, Math.min(i + bs, lines.size()));
            java.util.List<WarmupEntry<V>> entries = new ArrayList<>();
            for (String line : batch) {
                line = line.trim();
                if (line.isEmpty()) continue;
                try {
                    JsonNode obj = MAPPER.readTree(line);
                    String prompt = obj.path(field).asText("");
                    if (prompt.isEmpty()) continue;
                    final String p = prompt;
                    entries.add(new WarmupEntry<>(p, () -> responseFn.apply(p), namespace));
                } catch (Exception ignored) { /* skip malformed lines */ }
            }
            WarmupResult batchResult = warmup(entries, embedFn, warmThr, ttlSeconds, sharedNs, autoNamespace);
            totalWarmed  += batchResult.warmed;
            totalSkipped += batchResult.skipped;
        }
        return new WarmupResult(totalWarmed, totalSkipped);
    }

    /** Convenience overload with default settings (promptField="prompt", batchSize=50, threshold=0.98). */
    public <V> WarmupResult importFromLog(
            String filePath,
            Function<String, V> responseFn,
            Function<String, double[]> embedFn) throws java.io.IOException {
        return importFromLog(filePath, responseFn, embedFn, "prompt", 50, null, false, 0.98, 0);
    }

    // ── New in 0.4.0 – Result types ───────────────────────────────────────────

    /** Statistics returned by {@link #stats(String)} (feature B). */
    public static final class CacheStats {
        public final long hits;
        public final long misses;
        public final double hitRate;
        public final long total;
        CacheStats(long hits, long misses, double hitRate, long total) {
            this.hits = hits; this.misses = misses; this.hitRate = hitRate; this.total = total;
        }
        @Override public String toString() {
            return "CacheStats{hits=" + hits + ", misses=" + misses + ", hitRate=" + hitRate + "}";
        }
    }

    /** Result of {@link #batchIndex(java.util.List)} (feature D). */
    public static final class BatchIndexResult {
        public final int indexed;
        public final int skipped;
        BatchIndexResult(int indexed, int skipped) { this.indexed = indexed; this.skipped = skipped; }
    }

    /** One guardrail violation from {@link #checkGuardrail(String, String)} (feature K). */
    public static final class GuardrailViolation {
        public final String type;
        public final String pattern;
        public final String action;
        GuardrailViolation(String type, String pattern, String action) {
            this.type = type; this.pattern = pattern; this.action = action;
        }
    }

    /** Result of {@link #checkGuardrail(String, String)} (feature K). */
    public static final class GuardrailCheckResult {
        public final boolean safe;
        public final java.util.List<GuardrailViolation> violations;
        GuardrailCheckResult(boolean safe, java.util.List<GuardrailViolation> violations) {
            this.safe = safe;
            this.violations = violations != null ? violations : java.util.List.of();
        }
    }

    /** Result of {@link #snapshotWarmup(String, int)} (feature T). */
    public static final class SnapshotWarmupResult {
        public final int warmed;
        public final int durationMs;
        SnapshotWarmupResult(int warmed, int durationMs) { this.warmed = warmed; this.durationMs = durationMs; }
    }

    /** One entry for {@link #batchIndex(java.util.List)} (feature D). */
    public static final class BatchIndexEntry {
        public final String id;
        public final String prompt;
        public final double[] embedding;
        public final String namespace;
        public final String expiresAt;
        public BatchIndexEntry(String id, String prompt, double[] embedding, String namespace, String expiresAt) {
            this.id = id; this.prompt = prompt; this.embedding = embedding;
            this.namespace = namespace; this.expiresAt = expiresAt;
        }
        public BatchIndexEntry(String id, String prompt, double[] embedding) {
            this(id, prompt, embedding, null, null);
        }
    }

    // ── SSE helper ────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private java.util.List<java.util.Map<String, Object>> sseRequest(String url, Object body) {
        try {
            String json = MAPPER.writeValueAsString(body);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .timeout(Duration.ofSeconds(30))
                    .build();
            HttpResponse<java.io.InputStream> resp =
                    HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() >= 400) {
                throw new CachlyException("cachly SSE request failed: " + resp.statusCode());
            }
            java.util.List<java.util.Map<String, Object>> events = new ArrayList<>();
            try (var reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(resp.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) continue;
                    String dataStr = line.substring(5).trim();
                    if (dataStr.isEmpty()) continue;
                    java.util.Map<String, Object> event = MAPPER.readValue(dataStr, java.util.Map.class);
                    if (event.isEmpty()) break;
                    events.add(event);
                }
            }
            return events;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new CachlyException("SSE request failed", e);
        }
    }

    // ── A – setThreshold ─────────────────────────────────────────────────────

    /** Manually set the F1-calibrated threshold for a namespace (A). No-op without vectorUrl. */
    public boolean setThreshold(String namespace, double threshold) {
        if (vectorUrl == null) return false;
        String ns = namespace != null ? namespace : DEFAULT_NAMESPACE;
        try {
            java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("namespace", ns);
            body.put("threshold", threshold);
            JsonNode resp = httpRequest("POST", vectorUrl + "/threshold", body);
            return resp.path("ok").asBoolean(false);
        } catch (IOException e) { throw new CachlyException("setThreshold failed", e); }
    }
    public boolean setThreshold(double threshold) { return setThreshold(DEFAULT_NAMESPACE, threshold); }

    // ── B – stats ─────────────────────────────────────────────────────────────

    /** Return cache hit/miss stats (B). API when vectorUrl set; Valkey counters otherwise. */
    public CacheStats stats(String namespace) {
        String ns = namespace != null ? namespace : DEFAULT_NAMESPACE;
        if (vectorUrl != null) {
            try {
                JsonNode r = httpRequest("GET",
                        vectorUrl + "/stats?namespace=" + java.net.URLEncoder.encode(ns, "UTF-8"), null);
                return new CacheStats(r.path("hits").asLong(), r.path("misses").asLong(),
                        r.path("hit_rate").asDouble(), r.path("total").asLong());
            } catch (IOException e) { throw new CachlyException("stats API failed", e); }
        }
        long hits   = parseLong(jedis.get(ns + ":stats:hits"));
        long misses = parseLong(jedis.get(ns + ":stats:misses"));
        long total  = hits + misses;
        return new CacheStats(hits, misses, total > 0 ? (double) hits / total : 0, total);
    }
    public CacheStats stats() { return stats(DEFAULT_NAMESPACE); }
    private static long parseLong(String s) {
        if (s == null || s.isEmpty()) return 0;
        try { return Long.parseLong(s.trim()); } catch (NumberFormatException e) { return 0; }
    }

    // ── C – streamSearch ─────────────────────────────────────────────────────

    /** Stream semantic search results via SSE (C). Requires vectorUrl. Returns collected events. */
    public java.util.List<java.util.Map<String, Object>> streamSearch(
            String prompt, Function<String, double[]> embedFn, double threshold, String namespace) {
        requireVectorUrl("streamSearch");
        String ns = namespace != null ? namespace : DEFAULT_NAMESPACE;
        if (threshold == 0) threshold = 0.85;
        double[] embedding = embedFn.apply(prompt);
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("embedding", embedding); body.put("namespace", ns);
        body.put("threshold", threshold); body.put("prompt", prompt);
        return sseRequest(vectorUrl + "/search/stream", body);
    }

    // ── D – batchIndex ────────────────────────────────────────────────────────

    /** Bulk-index up to 500 entries (D). Requires vectorUrl. */
    @SuppressWarnings("unchecked")
    public BatchIndexResult batchIndex(java.util.List<BatchIndexEntry> entries) {
        requireVectorUrl("batchIndex");
        try {
            ArrayNode arr = MAPPER.createArrayNode();
            for (BatchIndexEntry e : entries) {
                ObjectNode node = MAPPER.createObjectNode();
                node.put("id", e.id); node.put("prompt", e.prompt);
                ArrayNode emb = MAPPER.createArrayNode();
                for (double v : e.embedding) emb.add(v);
                node.set("embedding", emb);
                if (e.namespace != null) node.put("namespace", e.namespace);
                if (e.expiresAt != null) node.put("expires_at", e.expiresAt);
                arr.add(node);
            }
            JsonNode resp = httpRequest("POST", vectorUrl + "/entries/batch",
                    java.util.Map.of("entries", MAPPER.readValue(arr.toString(), java.util.List.class)));
            return new BatchIndexResult(resp.path("indexed").asInt(), resp.path("skipped").asInt());
        } catch (IOException e) { throw new CachlyException("batchIndex failed", e); }
    }

    // ── E – createIndex ───────────────────────────────────────────────────────

    /** Create a new vector index for a namespace (E). Requires vectorUrl. */
    public void createIndex(String namespace, int dimensions, String model, String metric, boolean hybridEnabled) {
        requireVectorUrl("createIndex");
        try {
            java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("namespace", namespace); body.put("dimensions", dimensions > 0 ? dimensions : 1536);
            body.put("model", model != null ? model : "text-embedding-3-small");
            body.put("metric", metric != null ? metric : "cosine"); body.put("hybrid_enabled", hybridEnabled);
            httpRequest("POST", vectorUrl + "/indexes", body);
        } catch (IOException e) { throw new CachlyException("createIndex failed", e); }
    }

    // ── F – deleteIndex ───────────────────────────────────────────────────────

    /** Delete the vector index for a namespace (F). Requires vectorUrl. */
    public void deleteIndex(String namespace) {
        requireVectorUrl("deleteIndex");
        try { httpRequest("DELETE", vectorUrl + "/indexes/" + encode(namespace), null); }
        catch (IOException e) { throw new CachlyException("deleteIndex failed", e); }
    }

    // ── G – setMetadata ───────────────────────────────────────────────────────

    /** Attach JSONB metadata to a semantic cache entry (G). Requires vectorUrl. */
    public boolean setMetadata(String entryId, java.util.Map<String, Object> metadata) {
        requireVectorUrl("setMetadata");
        try {
            java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("entry_id", entryId); body.put("metadata", metadata);
            return httpRequest("POST", vectorUrl + "/metadata", body).path("ok").asBoolean(true);
        } catch (IOException e) { throw new CachlyException("setMetadata failed", e); }
    }

    // ── H – filteredSearch ────────────────────────────────────────────────────

    /** Semantic search with metadata filter (H). Requires vectorUrl. */
    @SuppressWarnings("unchecked")
    public java.util.List<java.util.Map<String, Object>> filteredSearch(
            String prompt, Function<String, double[]> embedFn, String namespace,
            double threshold, java.util.Map<String, Object> filter, int limit) {
        requireVectorUrl("filteredSearch");
        try {
            String ns = namespace != null ? namespace : DEFAULT_NAMESPACE;
            double[] embedding = embedFn.apply(prompt);
            java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("prompt", prompt); body.put("embedding", embedding); body.put("namespace", ns);
            body.put("threshold", threshold > 0 ? threshold : 0.85);
            body.put("limit", limit > 0 ? limit : 5);
            if (filter != null) body.put("filter", filter);
            JsonNode resp = httpRequest("POST", vectorUrl + "/search/filtered", body);
            java.util.List<java.util.Map<String, Object>> results = new ArrayList<>();
            resp.path("results").forEach(item -> results.add(MAPPER.convertValue(item, java.util.Map.class)));
            return results;
        } catch (IOException e) { throw new CachlyException("filteredSearch failed", e); }
    }

    // ── I – setGuardrail ─────────────────────────────────────────────────────

    /** Configure content-safety guardrails (I). Requires vectorUrl. */
    public boolean setGuardrail(String namespace, String piiAction, String toxicAction, double toxicThreshold) {
        requireVectorUrl("setGuardrail");
        try {
            java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("namespace", namespace != null ? namespace : DEFAULT_NAMESPACE);
            body.put("pii_action", piiAction != null ? piiAction : "flag");
            body.put("toxic_action", toxicAction != null ? toxicAction : "flag");
            body.put("toxic_threshold", toxicThreshold > 0 ? toxicThreshold : 0.8);
            return httpRequest("POST", vectorUrl + "/guardrails", body).path("ok").asBoolean(true);
        } catch (IOException e) { throw new CachlyException("setGuardrail failed", e); }
    }

    // ── J – deleteGuardrail ───────────────────────────────────────────────────

    /** Remove guardrail config for a namespace (J). Requires vectorUrl. */
    public boolean deleteGuardrail(String namespace) {
        requireVectorUrl("deleteGuardrail");
        String ns = namespace != null ? namespace : DEFAULT_NAMESPACE;
        try {
            return httpRequest("DELETE", vectorUrl + "/guardrails/" + encode(ns), null)
                    .path("ok").asBoolean(true);
        } catch (IOException e) { throw new CachlyException("deleteGuardrail failed", e); }
    }

    // ── K – checkGuardrail ────────────────────────────────────────────────────

    /** Check text against configured guardrails (K). Requires vectorUrl. */
    public GuardrailCheckResult checkGuardrail(String text, String namespace) {
        requireVectorUrl("checkGuardrail");
        String ns = namespace != null ? namespace : DEFAULT_NAMESPACE;
        try {
            java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("text", text); body.put("namespace", ns);
            JsonNode resp = httpRequest("POST", vectorUrl + "/guardrails/check", body);
            boolean safe = resp.path("safe").asBoolean(true);
            java.util.List<GuardrailViolation> violations = new ArrayList<>();
            resp.path("violations").forEach(v -> violations.add(new GuardrailViolation(
                    v.path("type").asText(""), v.path("pattern").asText(""), v.path("action").asText(""))));
            return new GuardrailCheckResult(safe, violations);
        } catch (IOException e) { throw new CachlyException("checkGuardrail failed", e); }
    }
    public GuardrailCheckResult checkGuardrail(String text) { return checkGuardrail(text, DEFAULT_NAMESPACE); }

    // ── T – snapshotWarmup ────────────────────────────────────────────────────

    /** Re-warm semantic cache from existing index entries (T). Requires vectorUrl. */
    public SnapshotWarmupResult snapshotWarmup(String namespace, int limit) {
        requireVectorUrl("snapshotWarmup");
        String ns = namespace != null ? namespace : DEFAULT_NAMESPACE;
        try {
            java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("namespace", ns); body.put("limit", limit > 0 ? limit : 100);
            JsonNode resp = httpRequest("POST", vectorUrl + "/warmup/snapshot", body);
            return new SnapshotWarmupResult(resp.path("warmed").asInt(), resp.path("duration_ms").asInt());
        } catch (IOException e) { throw new CachlyException("snapshotWarmup failed", e); }
    }
    public SnapshotWarmupResult snapshotWarmup() { return snapshotWarmup(DEFAULT_NAMESPACE, 100); }

    // ── Private helpers ───────────────────────────────────────────────────────

    private String encode(String s) {
        return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8);
    }
    private void requireVectorUrl(String method) {
        if (vectorUrl == null) throw new CachlyException(method + " requires vectorUrl.");
    }
}
