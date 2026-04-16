package dev.cachly;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.junit.jupiter.api.Assertions.*;

// ── CosineSimilarity ──────────────────────────────────────────────────────────

class CosineSimilarityTest {

    @Test void identicalVectors_returnsOne() {
        double[] v = {1.0, 2.0, 3.0};
        assertEquals(1.0, SemanticCache.cosineSimilarity(v, v), 1e-9);
    }

    @Test void orthogonalVectors_returnsZero() {
        assertEquals(0.0, SemanticCache.cosineSimilarity(
            new double[]{1, 0}, new double[]{0, 1}), 1e-9);
    }

    @Test void zeroVector_returnsZero() {
        assertEquals(0.0, SemanticCache.cosineSimilarity(
            new double[]{0, 0}, new double[]{1, 2}));
    }

    @Test void oppositeVectors_returnsNegativeOne() {
        assertEquals(-1.0, SemanticCache.cosineSimilarity(
            new double[]{1, 0}, new double[]{-1, 0}), 1e-9);
    }

    @Test void similarVectors_highSimilarity() {
        double sim = SemanticCache.cosineSimilarity(
            new double[]{0.9, 0.1, 0.0}, new double[]{0.85, 0.15, 0.0});
        assertTrue(sim > 0.99, "Expected sim > 0.99 but got " + sim);
    }
}

// ── SemanticResult ────────────────────────────────────────────────────────────

class SemanticResultTest {

    @Test void hitResult_containsSimilarityAndValue() {
        SemanticResult<String> r = new SemanticResult<>("val", true, 0.95);
        assertTrue(r.isHit());
        assertEquals("val", r.getValue());
        assertEquals(0.95, r.getSimilarity());
    }

    @Test void missResult_hasNullSimilarity() {
        SemanticResult<String> r = new SemanticResult<>("val", false, null);
        assertFalse(r.isHit());
        assertNull(r.getSimilarity());
    }

    @Test void genericType_integer() {
        SemanticResult<Integer> r = new SemanticResult<>(42, true, 0.91);
        assertTrue(r.isHit());
        assertEquals(42, r.getValue());
    }
}

// ── §4 detectNamespace ────────────────────────────────────────────────────────

class DetectNamespaceTest {

    @ParameterizedTest
    @CsvSource({
        "def process(data): return data * 2",
        "const x = () => 42",
        "class MyService { constructor() {} }",
        "import React from \"react\"",
        "#!/usr/bin/env python3",
        "func main() { fmt.Println(\"hi\") }",
        "#include <iostream> int main() {}",
        "interface { bar(): void; }",
        "struct { host string }",
        "transform = lambda x: x * 2",
    })
    void detectsCodeNamespace(String prompt) {
        assertEquals("cachly:sem:code", SemanticCache.detectNamespace(prompt));
    }

    @ParameterizedTest
    @CsvSource({
        "translate this text to english",
        "übersetze diesen Text auf englisch",
        "bitte auf deutsch schreiben",
        "traduis ce texte en anglais",
        "vertaal naar het Frans",
    })
    void detectsTranslationNamespace(String prompt) {
        assertEquals("cachly:sem:translation", SemanticCache.detectNamespace(prompt));
    }

    @ParameterizedTest
    @CsvSource({
        "summarize this article for me",
        "summarise the following text",
        "tl;dr of this document",
        "fasse zusammen was in dem Text steht",
        "give me the key points of this paper",
        "explain in a nutshell",
    })
    void detectsSummaryNamespace(String prompt) {
        assertEquals("cachly:sem:summary", SemanticCache.detectNamespace(prompt));
    }

    @ParameterizedTest
    @CsvSource({
        "what is the capital of France?",
        "how does photosynthesis work?",
        "wer ist der aktuelle Bundeskanzler?",
        "wie funktioniert ein JWT?",
        "can you explain recursion?",
    })
    void detectsQaNamespace(String prompt) {
        assertEquals("cachly:sem:qa", SemanticCache.detectNamespace(prompt));
    }

    @Test void trailingQuestionMark_isQa() {
        assertEquals("cachly:sem:qa", SemanticCache.detectNamespace("Is Redis faster than Memcached?"));
    }

    @ParameterizedTest
    @CsvSource({
        "Write a poem about autumn",
        "Tell me a story about dragons",
        "Generate a product description for running shoes",
    })
    void detectsCreativeNamespace(String prompt) {
        assertEquals("cachly:sem:creative", SemanticCache.detectNamespace(prompt));
    }

    @Test void codeTakesPriorityOverTranslation() {
        assertEquals("cachly:sem:code",
            SemanticCache.detectNamespace("translate this function def foo(): pass"));
    }

    @Test void isCaseInsensitive() {
        assertEquals("cachly:sem:code",        SemanticCache.detectNamespace("CONST X = 1"));
        assertEquals("cachly:sem:translation", SemanticCache.detectNamespace("TRANSLATE TO GERMAN"));
        assertEquals("cachly:sem:summary",     SemanticCache.detectNamespace("SUMMARIZE THIS"));
        assertEquals("cachly:sem:qa",          SemanticCache.detectNamespace("WHAT IS GRAVITY?"));
    }

    @Test void trimsWhitespace() {
        assertEquals("cachly:sem:qa",   SemanticCache.detectNamespace("   what is dark matter?   "));
        assertEquals("cachly:sem:code", SemanticCache.detectNamespace("  const x = 1  "));
    }
}

// ── normalizePrompt ───────────────────────────────────────────────────────────

class NormalizePromptTest {

    @Test void removesDefaultFillerWords() {
        String result = SemanticCache.normalizePrompt("please tell me about Redis", null);
        assertFalse(result.contains("please"), "Filler 'please' should be removed");
        assertTrue(result.contains("tell me about redis"),
            "Non-filler words must remain, got: " + result);
    }

    @Test void lowercasesText() {
        assertEquals("what is redis?", SemanticCache.normalizePrompt("WHAT IS REDIS?", null));
    }

    @Test void collapsesExtraWhitespace() {
        String result = SemanticCache.normalizePrompt("what   is   redis?", null);
        assertFalse(result.contains("  "), "Extra spaces should be collapsed");
    }

    @Test void normalizesTrailingExclamation() {
        String result = SemanticCache.normalizePrompt("what is redis!", null);
        assertTrue(result.endsWith("?"), "Trailing ! should become ?, got: " + result);
    }

    @Test void acceptsCustomFillerWords() {
        String result = SemanticCache.normalizePrompt("yo what is redis?", new String[]{"yo"});
        assertFalse(result.startsWith("yo"), "Custom filler 'yo' must be removed");
    }

    @Test void emptyStringReturnsEmpty() {
        assertEquals("", SemanticCache.normalizePrompt("", null));
    }
}

// ── §7 quantizeEmbedding ──────────────────────────────────────────────────────

class QuantizeEmbeddingTest {

    @Test void minValueMapsToNeg128_maxMapsTo127() {
        ObjectNode q = SemanticCache.quantizeEmbedding(new double[]{0.0, 1.0});
        assertEquals(-128, q.get("values").get(0).asInt());
        assertEquals(127,  q.get("values").get(1).asInt());
    }

    @Test void constantVectorAllZeros() {
        ObjectNode q = SemanticCache.quantizeEmbedding(new double[]{0.5, 0.5, 0.5});
        for (int i = 0; i < 3; i++) {
            assertEquals(0, q.get("values").get(i).asInt());
        }
        assertEquals(0.5, q.get("min").asDouble(), 1e-9);
        assertEquals(0.5, q.get("max").asDouble(), 1e-9);
    }

    @Test void allValuesInInt8Range() {
        double[] vec = new double[16];
        for (int i = 0; i < 16; i++) vec[i] = Math.sin(i);
        ObjectNode q = SemanticCache.quantizeEmbedding(vec);
        q.get("values").forEach(n -> {
            int v = n.asInt();
            assertTrue(v >= -128 && v <= 127,
                "int8 value out of range: " + v);
        });
    }

    @Test void preservesMinMax() {
        double[] vec = {0.1, 0.4, 0.9};
        ObjectNode q = SemanticCache.quantizeEmbedding(vec);
        assertEquals(0.1, q.get("min").asDouble(), 1e-9);
        assertEquals(0.9, q.get("max").asDouble(), 1e-9);
    }
}

// ── §8 WarmupEntry and WarmupResult ───────────────────────────────────────────

class WarmupTypesTest {

    @Test void warmupEntry_storesPromptAndFn() {
        SemanticCache.WarmupEntry<String> entry =
            new SemanticCache.WarmupEntry<>("What is Redis?", () -> "Redis is an in-memory store.");
        assertEquals("What is Redis?", entry.prompt);
        assertEquals("Redis is an in-memory store.", entry.fn.get());
        assertNull(entry.namespace, "Namespace should be null by default");
    }

    @Test void warmupEntry_acceptsNamespaceOverride() {
        SemanticCache.WarmupEntry<String> entry =
            new SemanticCache.WarmupEntry<>("hello", () -> "world", "my:custom:ns");
        assertEquals("my:custom:ns", entry.namespace);
    }

    @Test void warmupResult_exposesCounters() {
        SemanticCache.WarmupResult r = new SemanticCache.WarmupResult(5, 2);
        assertEquals(5, r.warmed);
        assertEquals(2, r.skipped);
    }

    @Test void warmupResult_toString_containsCounts() {
        SemanticCache.WarmupResult r = new SemanticCache.WarmupResult(3, 1);
        String s = r.toString();
        assertTrue(s.contains("3"), "toString must contain warmed count");
        assertTrue(s.contains("1"), "toString must contain skipped count");
    }
}

