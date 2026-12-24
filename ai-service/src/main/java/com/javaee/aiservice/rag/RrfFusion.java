package com.javaee.aiservice.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Merges vector and BM25 recall lists with weighted reciprocal rank fusion.
 * Ranks start at one; a missing route contributes zero and duplicate ids do not consume another rank.
 */
final class RrfFusion {

    static final double RANK_CONSTANT = 60.0d;
    static final double VECTOR_WEIGHT = 0.65d;
    static final double BM25_WEIGHT = 0.35d;

    private RrfFusion() {
    }

    static List<Map<String, Object>> fuse(List<Map<String, Object>> vectorResults,
                                          List<Map<String, Object>> bm25Results,
                                          int topK) {
        if (topK <= 0) {
            return List.of();
        }

        Map<String, Map<String, Object>> candidates = new LinkedHashMap<>();
        addRoute(vectorResults, candidates, true);
        addRoute(bm25Results, candidates, false);

        List<Map<String, Object>> ranked = new ArrayList<>(candidates.values());
        for (Map<String, Object> candidate : ranked) {
            int vectorRank = intValue(candidate.get("vectorRank"), 0);
            int bm25Rank = intValue(candidate.get("bm25Rank"), 0);
            double score = 0.0d;
            if (vectorRank > 0) {
                score += VECTOR_WEIGHT / (RANK_CONSTANT + vectorRank);
            }
            if (bm25Rank > 0) {
                score += BM25_WEIGHT / (RANK_CONSTANT + bm25Rank);
            }
            float retrievalScore = (float) score;
            candidate.put("retrievalScore", retrievalScore);
            candidate.put("source", vectorRank > 0 && bm25Rank > 0 ? "hybrid"
                    : vectorRank > 0 ? "vector" : "bm25");
        }

        ranked.sort(Comparator.<Map<String, Object>>comparingDouble(
                        candidate -> floatValue(candidate.get("retrievalScore"), 0.0f))
                .reversed()
                .thenComparingInt(candidate -> intValue(candidate.get("vectorRank"), Integer.MAX_VALUE))
                .thenComparingInt(candidate -> intValue(candidate.get("bm25Rank"), Integer.MAX_VALUE))
                .thenComparing(candidate -> String.valueOf(candidate.get("id"))));
        return new ArrayList<>(ranked.subList(0, Math.min(topK, ranked.size())));
    }

    private static void addRoute(List<Map<String, Object>> routeResults,
                                 Map<String, Map<String, Object>> candidates,
                                 boolean vectorRoute) {
        if (routeResults == null) {
            return;
        }
        Set<String> seenIds = new HashSet<>();
        int rank = 0;
        for (Map<String, Object> raw : routeResults) {
            if (raw == null || raw.get("id") == null) {
                continue;
            }
            String id = String.valueOf(raw.get("id"));
            if (id.isBlank() || !seenIds.add(id)) {
                continue;
            }
            rank++;
            Map<String, Object> candidate = candidates.get(id);
            if (candidate == null) {
                candidate = new LinkedHashMap<>(raw);
                candidate.put("id", id);
                candidate.put("vectorRank", 0);
                candidate.put("bm25Rank", 0);
                candidate.put("vectorSimilarity", 0.0f);
                candidate.put("bm25Score", 0.0f);
                candidates.put(id, candidate);
            } else {
                for (Map.Entry<String, Object> entry : raw.entrySet()) {
                    candidate.putIfAbsent(entry.getKey(), entry.getValue());
                }
            }

            if (vectorRoute) {
                Object rawSimilarity = raw.containsKey("vectorSimilarity")
                        ? raw.get("vectorSimilarity") : raw.get("similarity");
                candidate.put("vectorRank", rank);
                candidate.put("vectorSimilarity", floatValue(rawSimilarity, 0.0f));
            } else {
                Object rawScore = raw.containsKey("bm25Score") ? raw.get("bm25Score") : raw.get("similarity");
                candidate.put("bm25Rank", rank);
                candidate.put("bm25Score", floatValue(rawScore, 0.0f));
            }
        }
    }

    private static float floatValue(Object value, float fallback) {
        if (!(value instanceof Number number)) {
            return fallback;
        }
        double converted = number.doubleValue();
        return Double.isFinite(converted) ? (float) converted : fallback;
    }

    private static int intValue(Object value, int fallback) {
        return value instanceof Number number ? number.intValue() : fallback;
    }
}
