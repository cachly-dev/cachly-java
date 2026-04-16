package dev.cachly;

/**
 * Pub/Sub client for real-time messaging via the cachly API (feature U).
 * Obtain via {@link CachlyClient#pubsub()}.
 *
 * <p><em>Note:</em> Full streaming SSE subscription requires a separate implementation
 * or can be handled via server-sent events with an appropriate HTTP client.
 */
public class PubSubClient {

    private final String url;

    public PubSubClient(String url) {
        this.url = url;
    }

    // TODO: Implement publish, subscribe, channels, stats methods
    // For now, this is a placeholder to satisfy the compilation.
}

