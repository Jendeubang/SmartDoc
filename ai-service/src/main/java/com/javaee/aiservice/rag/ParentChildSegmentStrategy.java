package com.javaee.aiservice.rag;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P2 Parent-Child Heading- & Table-Aware Chunking Strategy.
 *
 * Splits enterprise documents into coherent Parent sections (preserving Markdown/Word headings,
 * numbered clauses, and Markdown tables up to ~1000 chars), then slices each Parent into
 * overlapping Child chunks (~260 chars with ~50-char overlap on sentence boundaries).
 *
 * At retrieval time, BM25 / vector search hits the tight Child chunk for high precision,
 * and KnowledgeBase expands the hit to its full Parent section for coherent generation
 * (especially effective for lightweight local models such as qwen2.5:3b).
 */
@Component
public class ParentChildSegmentStrategy implements SegmentStrategy {
    private static final int MAX_PARENT_CHARS = 1000;
    private static final int SUBHEADING_MIN_FLUSH_CHARS = 450;
    private static final int CHILD_TARGET_CHARS = 260;
    private static final int CHILD_OVERLAP_CHARS = 50;

    private static final Pattern MAJOR_HEADING_PATTERN = Pattern.compile(
            "^(#\\s+.+|第[一二三四五六七八九十百千0-9]+[章篇部]\\s*.*)$");
    private static final Pattern SUB_HEADING_PATTERN = Pattern.compile(
            "^(#{2,6}\\s+.+|第[一二三四五六七八九十百千0-9]+[节条]\\s*.*|[一二三四五六七八九十]+、\\s*.+)$");
    private static final Pattern NUMBERED_HEADING_PATTERN = Pattern.compile(
            "^\\d+(\\.\\d+){0,2}[、.\\s]+\\S.*$");
    private static final Pattern SENTENCE_END_PATTERN = Pattern.compile("[。！？；.!?;]$");

    @Override
    public String getStrategyName() {
        return "PARENT_CHILD";
    }

    @Override
    public List<Segment> segment(String documentId, String content) {
        if (content == null || content.trim().isEmpty()) {
            return Collections.emptyList();
        }
        List<ParentSection> parents = splitIntoParents(documentId, content);
        List<Segment> children = new ArrayList<>();
        int globalIndex = 0;

        for (ParentSection parent : parents) {
            List<String> childTexts = sliceIntoChildren(parent.content());
            for (String childText : childTexts) {
                String segId = documentId + "_pc_" + globalIndex;
                Segment seg = new Segment(segId, documentId, childText, globalIndex, parent.title());
                seg.setParentId(parent.parentId());
                seg.setParentTitle(parent.title());
                seg.setParentContent(parent.content());
                children.add(seg);
                globalIndex++;
            }
        }

        // Link prev/next siblings for seamless context navigation
        for (int i = 0; i < children.size(); i++) {
            if (i > 0) children.get(i).setPrevChunkId(children.get(i - 1).getSegmentId());
            if (i < children.size() - 1) children.get(i).setNextChunkId(children.get(i + 1).getSegmentId());
        }
        return children;
    }

    List<ParentSection> splitIntoParents(String documentId, String rawContent) {
        String normalized = rawContent.replace("\r\n", "\n").replace("\r", "\n").trim();
        String[] lines = normalized.split("\n");
        List<ParentSection> sections = new ArrayList<>();
        String currentTitle = "正文";
        StringBuilder buf = new StringBuilder();
        int parentIdx = 0;
        boolean insideTable = false;
        boolean bufHasTable = false;
        boolean hasBodyContent = false;
        boolean inFrontmatter = lines.length > 0 && "---".equals(lines[0].trim());
        boolean frontmatterClosed = false;

        for (int i = 0; i < lines.length; i++) {
            String rawLine = lines[i];
            String line = rawLine.trim();

            if (inFrontmatter) {
                if (buf.length() > 0) buf.append("\n");
                buf.append(rawLine);
                if (i == 0) {
                    continue;
                }
                if (line.startsWith("title:") && "正文".equals(currentTitle)) {
                    String fmTitle = line.substring(6).trim();
                    if (!fmTitle.isEmpty()) currentTitle = cleanHeading(fmTitle);
                }
                if ("---".equals(line)) {
                    inFrontmatter = false;
                    frontmatterClosed = true;
                }
                continue;
            }

            boolean isTableLine = line.startsWith("|") && line.endsWith("|");
            boolean isMajor = !isTableLine && line.length() <= 80 && isMajorHeading(line);
            boolean isSub = !isTableLine && !isMajor && line.length() <= 80 && isSubHeading(line);

            if (isMajor && hasBodyContent && buf.length() > 0) {
                parentIdx = flushParentBlocks(sections, documentId, currentTitle, buf.toString().trim(), parentIdx);
                buf.setLength(0);
                currentTitle = cleanHeading(line);
                buf.append(line);
                insideTable = false;
                bufHasTable = false;
                hasBodyContent = false;
                continue;
            }
            if (isMajor) {
                currentTitle = cleanHeading(line);
                if (buf.length() > 0) buf.append("\n");
                buf.append(rawLine);
                frontmatterClosed = false;
                continue;
            }

            if (isSub && hasBodyContent && (buf.length() >= SUBHEADING_MIN_FLUSH_CHARS || bufHasTable)) {
                parentIdx = flushParentBlocks(sections, documentId, currentTitle, buf.toString().trim(), parentIdx);
                buf.setLength(0);
                currentTitle = cleanHeading(line);
                buf.append(line);
                insideTable = false;
                bufHasTable = false;
                hasBodyContent = false;
                continue;
            }
            if (isSub && "正文".equals(currentTitle)) {
                currentTitle = cleanHeading(line);
            }

            // Never break in the middle of a Markdown table block
            if (!isTableLine && insideTable && buf.length() >= MAX_PARENT_CHARS) {
                parentIdx = flushParentBlocks(sections, documentId, currentTitle, buf.toString().trim(), parentIdx);
                buf.setLength(0);
                bufHasTable = false;
                hasBodyContent = false;
            }
            insideTable = isTableLine;
            if (isTableLine) bufHasTable = true;

            if (!isTableLine && line.isEmpty() && buf.length() >= MAX_PARENT_CHARS) {
                parentIdx = flushParentBlocks(sections, documentId, currentTitle, buf.toString().trim(), parentIdx);
                buf.setLength(0);
                bufHasTable = false;
                hasBodyContent = false;
                continue;
            }

            if (buf.length() > 0) buf.append("\n");
            buf.append(rawLine);
            if (!line.isEmpty() && !isSub && !frontmatterClosed) {
                hasBodyContent = true;
            }
            if (!line.isEmpty()) {
                frontmatterClosed = false;
            }
        }

        if (buf.length() > 0) {
            flushParentBlocks(sections, documentId, currentTitle, buf.toString().trim(), parentIdx);
        }
        return sections;
    }

    private boolean isMajorHeading(String line) {
        return MAJOR_HEADING_PATTERN.matcher(line).matches();
    }

    private boolean isSubHeading(String line) {
        if (SUB_HEADING_PATTERN.matcher(line).matches()) {
            return true;
        }
        return line.length() <= 36
                && NUMBERED_HEADING_PATTERN.matcher(line).matches()
                && !SENTENCE_END_PATTERN.matcher(line).find();
    }

    private int flushParentBlocks(List<ParentSection> sections, String documentId,
                                  String title, String text, int parentIdx) {
        if (text == null || text.isBlank()) return parentIdx;
        if (text.length() <= MAX_PARENT_CHARS || looksLikeSingleTable(text)) {
            sections.add(new ParentSection(documentId + "_parent_" + parentIdx, title, text));
            return parentIdx + 1;
        }
        int start = 0;
        int len = text.length();
        while (start < len) {
            int end = Math.min(len, start + MAX_PARENT_CHARS);
            if (end < len) {
                int splitAt = findNaturalBreak(text, start + MAX_PARENT_CHARS / 2, end);
                if (splitAt > start) end = splitAt;
            }
            String piece = text.substring(start, end).trim();
            if (!piece.isEmpty()) {
                sections.add(new ParentSection(documentId + "_parent_" + parentIdx, title, piece));
                parentIdx++;
            }
            if (end >= len) break;
            start = Math.max(end - 80, start + 1);
        }
        return parentIdx;
    }

    List<String> sliceIntoChildren(String parentText) {
        if (parentText == null || parentText.isBlank()) return Collections.emptyList();
        String trimmed = parentText.trim();
        if (trimmed.length() <= CHILD_TARGET_CHARS + 60 || looksLikeSingleTable(trimmed)) {
            return List.of(trimmed);
        }
        List<String> chunks = new ArrayList<>();
        int start = 0;
        int len = trimmed.length();
        while (start < len) {
            int end = Math.min(len, start + CHILD_TARGET_CHARS);
            if (end < len) {
                int breakAt = findNaturalBreak(trimmed, start + CHILD_TARGET_CHARS / 2, end);
                if (breakAt > start) end = breakAt;
            }
            String piece = trimmed.substring(start, end).trim();
            if (!piece.isEmpty()) chunks.add(piece);
            if (end >= len) break;
            int nextStart = Math.max(end - CHILD_OVERLAP_CHARS, start + 1);
            // Snap overlap start forward past any punctuation fragment
            while (nextStart < end && isTrailingPunctuation(trimmed.charAt(nextStart))) {
                nextStart++;
            }
            start = nextStart;
        }
        return chunks;
    }

    private int findNaturalBreak(String text, int minPos, int maxPos) {
        int nl = text.lastIndexOf('\n', maxPos - 1);
        if (nl >= minPos) return nl + 1;
        for (int i = maxPos - 1; i >= minPos; i--) {
            char c = text.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '；' || c == '.' || c == '!' || c == '?') {
                return i + 1;
            }
        }
        return maxPos;
    }

    private boolean isTrailingPunctuation(char c) {
        return c == '。' || c == '！' || c == '？' || c == '；' || c == '，' || c == '.' || c == ',' || c == '\n';
    }

    private boolean looksLikeSingleTable(String text) {
        String[] lines = text.split("\n");
        int tableLines = 0;
        for (String l : lines) {
            String t = l.trim();
            if (t.startsWith("|") && t.endsWith("|")) tableLines++;
        }
        return tableLines >= 2 && tableLines >= lines.length * 0.6;
    }

    private String cleanHeading(String raw) {
        String cleaned = raw.replaceFirst("^#{1,6}\\s*", "").trim();
        return cleaned.length() > 60 ? cleaned.substring(0, 60) : cleaned;
    }

    public record ParentSection(String parentId, String title, String content) {}
}
