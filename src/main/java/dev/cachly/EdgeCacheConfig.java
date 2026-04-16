package dev.cachly;

/**
 * Edge cache configuration for a cachly instance.
 * Returned by {@link EdgeCacheClient#getConfig()}.
 */
public class EdgeCacheConfig {
    private String id;
    private String instanceId;
    private boolean enabled;
    private int edgeTtl;
    private String workerUrl;
    private String cloudflareZoneId;
    private boolean purgeOnWrite;
    private boolean cacheSearchResults;
    private long totalHits;
    private long totalMisses;
    private double hitRate;

    // Default constructor for Jackson
    public EdgeCacheConfig() {}

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getInstanceId() { return instanceId; }
    public void setInstanceId(String instanceId) { this.instanceId = instanceId; }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public int getEdgeTtl() { return edgeTtl; }
    public void setEdgeTtl(int edgeTtl) { this.edgeTtl = edgeTtl; }

    public String getWorkerUrl() { return workerUrl; }
    public void setWorkerUrl(String workerUrl) { this.workerUrl = workerUrl; }

    public String getCloudflareZoneId() { return cloudflareZoneId; }
    public void setCloudflareZoneId(String cloudflareZoneId) { this.cloudflareZoneId = cloudflareZoneId; }

    public boolean isPurgeOnWrite() { return purgeOnWrite; }
    public void setPurgeOnWrite(boolean purgeOnWrite) { this.purgeOnWrite = purgeOnWrite; }

    public boolean isCacheSearchResults() { return cacheSearchResults; }
    public void setCacheSearchResults(boolean cacheSearchResults) { this.cacheSearchResults = cacheSearchResults; }

    public long getTotalHits() { return totalHits; }
    public void setTotalHits(long totalHits) { this.totalHits = totalHits; }

    public long getTotalMisses() { return totalMisses; }
    public void setTotalMisses(long totalMisses) { this.totalMisses = totalMisses; }

    public double getHitRate() { return hitRate; }
    public void setHitRate(double hitRate) { this.hitRate = hitRate; }

    @Override
    public String toString() {
        return "EdgeCacheConfig{enabled=" + enabled + ", edgeTtl=" + edgeTtl +
               ", workerUrl='" + workerUrl + "', hitRate=" + hitRate + "}";
    }
}

