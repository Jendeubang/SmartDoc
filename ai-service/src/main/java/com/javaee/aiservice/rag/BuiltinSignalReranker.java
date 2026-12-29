package com.javaee.aiservice.rag;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-cost deterministic 5-signal reranker + RRF low-vector-score semantic anchoring gate
 * (adapted from InfoHub internal/reranking/builtin_reranker.go).
 *
 * Signals:
 *   1. Title / filename token hit ratio (+0.08)
 *   2. Exact code / number / date token hit ratio (+0.07)
 *   3. CJK bigram coverage (+0.04)
 *   4. FAQ source / kbType confidence boost (+0.06 when base >= 0.48)
 *   5. OCR image extension noise penalty (-0.03 when base < 0.65)
 *
 * Anti-hallucination gate:
 *   Without strong lexical evidence (code hit >= 50% or CJK bigram coverage >= 35%),
 *   low vector similarity (< 0.55) or BM25-only hits (> 0.45) are anchored down
 *   and receive zero positive boost.
 */
public final class BuiltinSignalReranker {

    static final double MIN_BASE_SCORE = 0.35;
    static final double FAQ_MIN_BASE_SCORE = 0.48;
    static final double MAX_BOOST_LOW_BASE = 0.14;
    static final double MAX_BOOST_HIGH_BASE = 0.22;
    static final double TITLE_WEIGHT = 0.08;
    static final double CODE_WEIGHT = 0.07;
    static final double BIGRAM_WEIGHT = 0.04;
    static final double FAQ_BOOST = 0.06;
    static final double OCR_NOISE_PENALTY = 0.03;
    static final double ANCHOR_VECTOR_THRESHOLD = 0.55;
    static final double ANCHOR_BM25_CAP = 0.45;

    private static final Pattern CODE_TOKEN_RE = Pattern.compile("[A-Za-z0-9]+(?:[-_/+.][A-Za-z0-9]+)*");
    private static final Set<String> ASCII_STOPWORDS = Set.of(
            "a", "an", "the", "is", "are", "of", "to", "in", "for", "and", "or",
            "how", "what", "when", "where", "who", "why", "can", "do", "does"
    );
    private static final List<String> IMAGE_EXT_SUFFIXES = List.of(".png", ".jpg", ".jpeg", ".webp", ".bmp");

    private BuiltinSignalReranker() {
    }

    public static List<Map<String, Object>> rerank(String query, List<Map<String, Object>> candidates, int topK) {
        if (candidates == null || candidates.isEmpty() || topK <= 0) {
            return Collections.emptyList();
        }
        int limit = Math.min(topK, candidates.size());
        if (query == null || query.isBlank()) {
            List<Map<String, Object>> copy = new ArrayList<>(limit);
            for (int i = 0; i < limit; i++) {
                copy.add(new LinkedHashMap<>(candidates.get(i)));
            }
            return copy;
        }

        List<String> codes = extractCodeTokens(query);
        Set<String> bigrams = extractCjkBigramSet(query);
        List<String> queryTokens = extractMatchTokens(query);

        record ScoredItem(int idx, Map<String, Object> item, double score) {}
        List<ScoredItem> scored = new ArrayList<>(candidates.size());

        for (int i = 0; i < candidates.size(); i++) {
            Map<String, Object> raw = candidates.get(i);
            Map<String, Object> cp = new LinkedHashMap<>(raw);

            double vectorScore = extractVectorScore(raw);
            String source = stringVal(raw.get("source")).toLowerCase(Locale.ROOT);
            double base = extractBaseScore(raw, vectorScore);

            String title = (stringVal(raw.get("title")) + " "
                    + stringVal(raw.get("documentTitle")) + " "
                    + stringVal(raw.get("fileName"))).trim();
            String titleLower = title.toLowerCase(Locale.ROOT);
            String content = stringVal(raw.get("content"));
            String bodyLower = (title + "\n" + content).toLowerCase(Locale.ROOT);

            double codeRatio = codeHitRatio(codes, bodyLower);
            double bigramRatio = bigramCoverage(bigrams, bodyLower);
            boolean hasStrongLexicalEvidence = (!codes.isEmpty() && codeRatio >= 0.5) || bigramRatio >= 0.35;

            boolean rrfAnchored = false;
            if (!hasStrongLexicalEvidence) {
                if (vectorScore > 0 && vectorScore < ANCHOR_VECTOR_THRESHOLD && base > vectorScore) {
                    base = vectorScore;
                    rrfAnchored = true;
                } else if (vectorScore == 0 && "bm25".equals(source) && base > ANCHOR_BM25_CAP) {
                    base = ANCHOR_BM25_CAP;
                    rrfAnchored = true;
                }
            }

            double posBoost = 0.0;
            double penalty = 0.0;
            if (!rrfAnchored && base >= MIN_BASE_SCORE) {
                double titleRatio = tokenHitRatio(queryTokens, titleLower);
                if (titleRatio > 0) posBoost += TITLE_WEIGHT * titleRatio;
                if (!codes.isEmpty() && codeRatio > 0) posBoost += CODE_WEIGHT * codeRatio;
                if (!bigrams.isEmpty() && bigramRatio > 0) posBoost += BIGRAM_WEIGHT * bigramRatio;
                if (base >= FAQ_MIN_BASE_SCORE && isFaqCandidate(raw)) {
                    posBoost += FAQ_BOOST;
                }
                double maxBoost = base < 0.50 ? MAX_BOOST_LOW_BASE : MAX_BOOST_HIGH_BASE;
                if (posBoost > maxBoost) posBoost = maxBoost;
            }
            if (base < 0.65 && isOcrImageCandidate(titleLower)) {
                penalty = OCR_NOISE_PENALTY;
            }

            double finalScore = Math.max(0.0, Math.min(1.0, round4(base + posBoost - penalty)));
            double netBoost = round4(posBoost - penalty);

            cp.put("vectorScore", round4(vectorScore));
            cp.put("rrfAnchored", rrfAnchored);
            cp.put("signalBoost", netBoost);
            cp.put("builtinRerankScore", finalScore);
            cp.put("finalScore", (float) finalScore);
            if (!cp.containsKey("rerankProvider")) {
                cp.put("rerankProvider", "builtin-5signal");
            }
            scored.add(new ScoredItem(i, cp, finalScore));
        }

        scored.sort(Comparator.comparingDouble(ScoredItem::score).reversed()
                .thenComparingInt(ScoredItem::idx));

        List<Map<String, Object>> out = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            out.add(scored.get(i).item());
        }
        return out;
    }

    public static double extractVectorScore(Map<String, Object> raw) {
        if (raw == null) return 0.0;
        double vs = doubleVal(raw.get("vectorScore"), -1.0);
        if (vs >= 0.0) return clamp01(vs);
        double vsim = doubleVal(raw.get("vectorSimilarity"), -1.0);
        if (vsim >= 0.0) return clamp01(vsim);
        String source = stringVal(raw.get("source")).toLowerCase(Locale.ROOT);
        if ("vector".equals(source) || "hybrid".equals(source)) {
            double sim = doubleVal(raw.get("similarity"), 0.0);
            if (sim > 0.0) return clamp01(sim);
        }
        return 0.0;
    }

    private static double extractBaseScore(Map<String, Object> raw, double vectorScore) {
        double rerankScore = doubleVal(raw.get("rerankScore"), -1.0);
        if (rerankScore >= 0.0 && rerankScore <= 1.0) return rerankScore;

        double base = doubleVal(raw.get("similarity"), -1.0);
        if (base >= 0.0 && base <= 1.0) {
            if (vectorScore > 0.0 && base < 0.05) {
                return vectorScore;
            }
            return base;
        }
        if (vectorScore > 0.0) return vectorScore;

        double retrieval = doubleVal(raw.get("retrievalScore"), -1.0);
        if (retrieval > 0.0) {
            // RRF scores typically live around 0.005..0.033; gently map onto [0, 0.72]
            return retrieval <= 0.05 ? Math.min(0.72, retrieval * 22.0) : clamp01(retrieval);
        }
        double bm25 = doubleVal(raw.get("bm25Score"), 0.0);
        if (bm25 > 0.0) {
            return Math.min(0.60, bm25 / (bm25 + 2.0));
        }
        return 0.0;
    }

    private static boolean isFaqCandidate(Map<String, Object> raw) {
        String kbType = stringVal(raw.get("kbType")).toLowerCase(Locale.ROOT);
        String sourceType = stringVal(raw.get("sourceType")).toLowerCase(Locale.ROOT);
        String docType = stringVal(raw.get("documentType")).toLowerCase(Locale.ROOT);
        return "faq".equals(kbType) || "faq".equals(sourceType) || "faq".equals(docType)
                || Boolean.TRUE.equals(raw.get("isFaq"));
    }

    private static boolean isOcrImageCandidate(String titleLower) {
        for (String ext : IMAGE_EXT_SUFFIXES) {
            if (titleLower.contains(ext)) return true;
        }
        return false;
    }

    static List<String> extractCodeTokens(String query) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Matcher m = CODE_TOKEN_RE.matcher(query);
        while (m.find()) {
            String tok = m.group().toLowerCase(Locale.ROOT);
            if (tok.length() < 2 || ASCII_STOPWORDS.contains(tok)) continue;
            if (seen.add(tok)) out.add(tok);
        }
        return out;
    }

    static Set<String> extractCjkBigramSet(String query) {
        StringBuilder cjk = new StringBuilder();
        for (int i = 0; i < query.length(); i++) {
            char ch = query.charAt(i);
            if (isCjk(ch)) cjk.append(ch);
        }
        Set<String> bigrams = new HashSet<>();
        for (int i = 0; i + 1 < cjk.length(); i++) {
            bigrams.add(cjk.substring(i, i + 2));
        }
        return bigrams;
    }

    private static List<String> extractMatchTokens(String query) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String c : extractCodeTokens(query)) {
            if (seen.add(c)) out.add(c);
        }
        for (String bg : extractCjkBigramSet(query)) {
            if (seen.add(bg)) out.add(bg);
        }
        return out;
    }

    private static double codeHitRatio(List<String> codes, String bodyLower) {
        if (codes.isEmpty()) return 0.0;
        int hits = 0;
        for (String code : codes) {
            if (bodyLower.contains(code)) hits++;
        }
        return (double) hits / codes.size();
    }

    private static double bigramCoverage(Set<String> bigrams, String bodyLower) {
        if (bigrams.isEmpty()) return 0.0;
        int hits = 0;
        for (String bg : bigrams) {
            if (bodyLower.contains(bg)) hits++;
        }
        return (double) hits / bigrams.size();
    }

    private static double tokenHitRatio(List<String> tokens, String textLower) {
        if (tokens.isEmpty() || textLower.isEmpty()) return 0.0;
        int hits = 0;
        for (String tok : tokens) {
            if (textLower.contains(tok)) hits++;
        }
        return (double) hits / tokens.size();
    }

    private static boolean isCjk(char ch) {
        Character.UnicodeBlock block = Character.UnicodeBlock.of(ch);
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS;
    }

    private static String stringVal(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static double doubleVal(Object v, double fallback) {
        if (v instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : fallback;
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                double d = Double.parseDouble(s.trim());
                return Double.isFinite(d) ? d : fallback;
            } catch (NumberFormatException ignored) { }
        }
        return fallback;
    }

    private static double clamp01(double v) {
        if (!Double.isFinite(v)) return 0.0;
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
