package dev.cachly;

/**
 * Result of a {@link SemanticCache#getOrSet} call.
 *
 * @param <T> type of the cached value
 */
public final class SemanticResult<T> {

    /**
     * Three-level confidence band for a semantic cache hit.
     *
     * <ul>
     *   <li>{@link #HIGH} – similarity ≥ highConfidenceThreshold (default 0.97).
     *       Serve directly, no quality check needed.</li>
     *   <li>{@link #MEDIUM} – similarity ≥ threshold. Consider A/B logging.</li>
     *   <li>{@link #UNCERTAIN} – cache miss (similarity &lt; threshold).</li>
     * </ul>
     */
    public enum Confidence { HIGH, MEDIUM, UNCERTAIN }

    private final T value;
    private final boolean hit;
    private final Double similarity;
    private final Confidence confidence;

    SemanticResult(T value, boolean hit, Double similarity, Confidence confidence) {
        this.value = value;
        this.hit = hit;
        this.similarity = similarity;
        this.confidence = confidence;
    }

    /** Backwards-compatible constructor (confidence defaults to null on miss). */
    SemanticResult(T value, boolean hit, Double similarity) {
        this(value, hit, similarity, null);
    }

    /** The resolved value (from cache or from the supplier). */
    public T getValue() { return value; }

    /** {@code true} if the value was served from the semantic cache. */
    public boolean isHit() { return hit; }

    /**
     * Cosine similarity of the cache hit (0–1). Only set when {@link #isHit()} is {@code true}.
     * @return similarity score or {@code null} on cache miss
     */
    public Double getSimilarity() { return similarity; }

    /**
     * Confidence band of the cache hit. Only set when {@link #isHit()} is {@code true}.
     * @return confidence or {@code null} on cache miss
     */
    public Confidence getConfidence() { return confidence; }

    @Override
    public String toString() {
        return "SemanticResult{hit=" + hit
                + (similarity != null ? ", similarity=" + String.format("%.3f", similarity) : "")
                + (confidence != null ? ", confidence=" + confidence : "")
                + ", value=" + value + "}";
    }
}

