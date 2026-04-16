package dev.cachly;

/**
 * Update request for edge cache configuration.
 * Used with {@link EdgeCacheClient#setConfig(EdgeCacheConfigUpdate)}.
 */
public class EdgeCacheConfigUpdate {
    private Boolean enabled;
    private Integer edgeTtl;
    private String workerUrl;
    private String cloudflareZoneId;
    private Boolean purgeOnWrite;
    private Boolean cacheSearchResults;

    public EdgeCacheConfigUpdate() {}

    public static Builder builder() {
        return new Builder();
    }

    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }

    public Integer getEdgeTtl() { return edgeTtl; }
    public void setEdgeTtl(Integer edgeTtl) { this.edgeTtl = edgeTtl; }

    public String getWorkerUrl() { return workerUrl; }
    public void setWorkerUrl(String workerUrl) { this.workerUrl = workerUrl; }

    public String getCloudflareZoneId() { return cloudflareZoneId; }
    public void setCloudflareZoneId(String cloudflareZoneId) { this.cloudflareZoneId = cloudflareZoneId; }

    public Boolean getPurgeOnWrite() { return purgeOnWrite; }
    public void setPurgeOnWrite(Boolean purgeOnWrite) { this.purgeOnWrite = purgeOnWrite; }

    public Boolean getCacheSearchResults() { return cacheSearchResults; }
    public void setCacheSearchResults(Boolean cacheSearchResults) { this.cacheSearchResults = cacheSearchResults; }

    /**
     * Builder for fluent construction.
     */
    public static class Builder {
        private final EdgeCacheConfigUpdate update = new EdgeCacheConfigUpdate();

        public Builder enabled(boolean v) {
            update.enabled = v;
            return this;
        }

        public Builder edgeTtl(int v) {
            update.edgeTtl = v;
            return this;
        }

        public Builder workerUrl(String v) {
            update.workerUrl = v;
            return this;
        }

        public Builder cloudflareZoneId(String v) {
            update.cloudflareZoneId = v;
            return this;
        }

        public Builder purgeOnWrite(boolean v) {
            update.purgeOnWrite = v;
            return this;
        }

        public Builder cacheSearchResults(boolean v) {
            update.cacheSearchResults = v;
            return this;
        }

        public EdgeCacheConfigUpdate build() {
            return update;
        }
    }
}

