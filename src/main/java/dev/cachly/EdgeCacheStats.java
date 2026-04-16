package dev.cachly;

/**
 * Edge cache hit/miss statistics.
 * Returned by {@link EdgeCacheClient#stats()}.
 */
public class EdgeCacheStats {
    private boolean enabled;
    private String workerUrl;
    private int edgeTtl;
    private long totalHits;
    private long totalMisses;
    private double hitRate;

    public EdgeCacheStats() {}

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public String getWorkerUrl() { return workerUrl; }
    public void setWorkerUrl(String workerUrl) { this.workerUrl = workerUrl; }

    public int getEdgeTtl() { return edgeTtl; }
    public void setEdgeTtl(int edgeTtl) { this.edgeTtl = edgeTtl; }

    public long getTotalHits() { return totalHits; }
    public void setTotalHits(long totalHits) { this.totalHits = totalHits; }

    public long getTotalMisses() { return totalMisses; }
    public void setTotalMisses(long totalMisses) { this.totalMisses = totalMisses; }

    public double getHitRate() { return hitRate; }
    public void setHitRate(double hitRate) { this.hitRate = hitRate; }

    @Override
    public String toString() {
        return "EdgeCacheStats{enabled=" + enabled + ", edgeTtl=" + edgeTtl +
               ", totalHits=" + totalHits + ", hitRate=" + hitRate + "}";
    }
}

