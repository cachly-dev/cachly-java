# cachly Java SDK

Official Java SDK for [cachly.dev](https://cachly.dev) – Managed Valkey/Redis cache.

**DSGVO-compliant · German servers · 30s provisioning**

## Installation

**Maven:**
```xml
<dependency>
  <groupId>dev.cachly</groupId>
  <artifactId>cachly-java</artifactId>
  <version>0.1.0-beta.1</version>
</dependency>
```

**Gradle:**
```groovy
implementation 'dev.cachly:cachly-java:0.1.0-beta.1'
```

> Requires Java 17+. Uses Jedis 5 and Jackson.

## Quick Start

```java
import dev.cachly.CachlyClient;

try (CachlyClient cache = CachlyClient.connect(System.getenv("CACHLY_URL"))) {

    // Set with TTL
    cache.set("user:42", Map.of("name", "Alice", "plan", "pro"), 300);

    // Get
    Map<?, ?> user = cache.get("user:42", Map.class);

    // Exists / delete
    cache.exists("user:42");
    cache.del("user:42");

    // Atomic counter
    long count = cache.incr("page:views");
}
```

## Get-or-Set Pattern

```java
Report report = cache.getOrSet(
    "report:monthly",
    () -> db.runExpensiveReport(),
    Report.class,
    60  // TTL seconds
);
```

## Semantic AI Cache (Speed / Business tiers)

```java
import dev.cachly.CachlyClient;
import dev.cachly.SemanticResult;

try (CachlyClient cache = CachlyClient.connect(System.getenv("CACHLY_URL"))) {

    SemanticResult<String> result = cache.semantic().getOrSet(
        userQuestion,
        () -> openAI.ask(userQuestion),          // expensive call on cache miss
        text -> openAI.embed(text),              // embedding function
        0.92,                                    // similarity threshold
        3600,                                    // TTL seconds
        "cachly:sem"                             // namespace
    );

    System.out.printf("%s %s%n",
        result.isHit() ? "⚡ hit (sim=" + result.getSimilarity() + ")" : "🔄 miss",
        result.getValue());
}
```

## Spring Boot Integration

```java
@Configuration
public class CachlyConfig {
    @Value("${cachly.url}") private String url;

    @Bean(destroyMethod = "close")
    public CachlyClient cachlyClient() {
        return CachlyClient.connect(url);
    }
}

// In a service:
@Service
public class UserService {
    private final CachlyClient cache;

    public UserService(CachlyClient cache) {
        this.cache = cache;
    }

    public User getUser(String id) {
        return cache.getOrSet("user:" + id, () -> userRepo.findById(id), User.class, 300);
    }
}
```

## API Reference

| Method | Description |
|---|---|
| `connect(url)` | Create client from Redis URL |
| `get(key, Class<T>)` | Get value (null if not found) |
| `set(key, value, ttlSeconds)` | Set value |
| `del(String... keys): long` | Delete keys |
| `exists(key): boolean` | Check existence |
| `expire(key, seconds)` | Update TTL |
| `incr(key): long` | Atomic increment |
| `getOrSet(key, fn, Class<T>, ttl)` | Get-or-set pattern |
| `semantic()` | `SemanticCache` helper |
| `raw()` | Direct `UnifiedJedis` access |

## Batch API – mehrere Ops in einem Round-Trip

Bündelt GET/SET/DEL/EXISTS/TTL-Ops in **einem** HTTP-Request oder einer Jedis-Pipeline.

```java
CachlyClient cache = CachlyClient.builder()
    .url(System.getenv("CACHLY_URL"))
    .batchUrl(System.getenv("CACHLY_BATCH_URL")) // optional
    .build();

List<BatchOpResult> results = cache.batch(List.of(
    BatchOp.get("user:1"),
    BatchOp.get("config:app"),
    BatchOp.set("visits", "42", 86400),
    BatchOp.exists("session:xyz"),
    BatchOp.ttl("token:abc")
));

String  user  = results.get(0).getValue();         // null on miss
boolean ok    = results.get(2).isOk();
boolean found = results.get(3).isExists();
long    secs  = results.get(4).getTtlSeconds();    // -1 = kein TTL, -2 = nicht vorhanden
```

## Environment Variables

```bash
CACHLY_URL=redis://:your-password@my-app.cachly.dev:30101
CACHLY_BATCH_URL=https://api.cachly.dev/v1/cache/YOUR_TOKEN   # optional
# Speed / Business tier – Semantic AI Cache:
CACHLY_VECTOR_URL=https://api.cachly.dev/v1/sem/your-vector-token
```

Find both values in your [cachly.dev dashboard](https://cachly.dev/instances).

## License


