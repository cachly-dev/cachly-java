package dev.cachly;

import java.util.List;

/**
 * Result of an edge cache purge operation.
 * Returned by {@link EdgeCacheClient#purge(EdgePurgeOptions)}.
 */
public class EdgePurgeResult {
    private int purged;
    private List<String> urls;

    public EdgePurgeResult() {}

    public int getPurged() { return purged; }
    public void setPurged(int purged) { this.purged = purged; }

    public List<String> getUrls() { return urls; }
    public void setUrls(List<String> urls) { this.urls = urls; }

    @Override
    public String toString() {
        return "EdgePurgeResult{purged=" + purged + ", urls=" + urls + "}";
    }
}

