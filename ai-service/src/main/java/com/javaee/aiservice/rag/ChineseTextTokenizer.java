package com.javaee.aiservice.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lightweight tokenizer for local BM25 retrieval: lower-cased alphanumeric words for Latin text and
 * overlapping character bigrams for Chinese runs. It keeps the retrieval implementation dependency-free.
 */
public final class ChineseTextTokenizer {

    private ChineseTextTokenizer() {
    }

    public static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return tokens;
        }

        String normalized = text.toLowerCase(Locale.ROOT);
        StringBuilder cjkRun = new StringBuilder();
        StringBuilder word = new StringBuilder();
        for (int offset = 0; offset < normalized.length(); ) {
            int codePoint = normalized.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (isCjk(codePoint)) {
                flushWord(tokens, word);
                cjkRun.appendCodePoint(codePoint);
            } else if (Character.isLetterOrDigit(codePoint)) {
                flushCjk(tokens, cjkRun);
                word.appendCodePoint(codePoint);
            } else {
                flushWord(tokens, word);
                flushCjk(tokens, cjkRun);
            }
        }
        flushWord(tokens, word);
        flushCjk(tokens, cjkRun);
        return tokens;
    }

    private static void flushWord(List<String> tokens, StringBuilder word) {
        if (word.length() > 0) {
            tokens.add(word.toString());
            word.setLength(0);
        }
    }

    private static void flushCjk(List<String> tokens, StringBuilder run) {
        if (run.length() == 0) {
            return;
        }
        int[] codePoints = run.codePoints().toArray();
        if (codePoints.length == 1) {
            tokens.add(new String(Character.toChars(codePoints[0])));
        } else {
            for (int i = 0; i < codePoints.length - 1; i++) {
                tokens.add(new StringBuilder()
                        .appendCodePoint(codePoints[i])
                        .appendCodePoint(codePoints[i + 1])
                        .toString());
            }
        }
        run.setLength(0);
    }

    private static boolean isCjk(int codePoint) {
        return (codePoint >= 0x3400 && codePoint <= 0x4DBF)
                || (codePoint >= 0x4E00 && codePoint <= 0x9FFF)
                || (codePoint >= 0xF900 && codePoint <= 0xFAFF)
                || (codePoint >= 0x20000 && codePoint <= 0x2EBEF)
                || (codePoint >= 0x30000 && codePoint <= 0x323AF);
    }
}
