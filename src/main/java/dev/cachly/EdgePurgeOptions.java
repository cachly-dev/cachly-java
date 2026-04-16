package dev.cachly;

import java.util.List;

/**
 * Options for purging edge cache entries.
 * Used with {@link EdgeCacheClient#purge(EdgePurgeOptions)}.
 */
public class EdgePurgeOptions {
    private List<String> namespaces;
    private List<String> urls;

    public EdgePurgeOptions() {}

    public static EdgePurgeOptions forNamespaces(List<String> namespaces) {
        EdgePurgeOptions o = new EdgePurgeOptions();
        o.namespaces = namespaces;
        return o;
    }

    public static EdgePurgeOptions forUrls(List<String> urls) {
        EdgePurgeOptions o = new EdgePurgeOptions();
        o.urls = urls;
        return o;
    }

    public List<String> getNamespaces() { return namespaces; }
    public void setNamespaces(List<String> namespaces) { this.namespaces = namespaces; }

    public List<String> getUrls() { return urls; }
    public void setUrls(List<String> urls) { this.urls = urls; }
}

