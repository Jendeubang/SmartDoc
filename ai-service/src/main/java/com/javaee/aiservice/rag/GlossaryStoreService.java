package com.javaee.aiservice.rag;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Enterprise synonym & terminology glossary store with 60s in-memory cache
 * (modeled on InfoHub internal/extension/glossary/store.go).
 */
@Service
public class GlossaryStoreService {
    private static final long CACHE_TTL_MS = 60_000L;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicLong version = new AtomicLong(1L);
    private volatile boolean schemaReady = false;
    private volatile CachedSynonyms cache;

    public GlossaryStoreService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long currentVersion() {
        return version.get();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void initSchema() {
        ensureTable();
    }

    public synchronized void ensureTable() {
        if (schemaReady || jdbc == null) return;
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS kb_glossary_term (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      canonical VARCHAR(128) NOT NULL,
                      aliases_json TEXT NOT NULL,
                      category VARCHAR(64) NULL,
                      updated_by BIGINT NULL,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                      INDEX idx_glossary_canonical (canonical)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            schemaReady = true;
        } catch (Exception ignored) { }
    }

    public void invalidateCache() {
        cache = null;
        version.incrementAndGet();
    }

    public Map<String, List<String>> getCustomSynonyms() {
        CachedSynonyms current = cache;
        long now = System.currentTimeMillis();
        if (current != null && (now - current.loadedAtMs) < CACHE_TTL_MS) {
            return current.map;
        }
        Map<String, List<String>> built = new LinkedHashMap<>();
        try {
            ensureTable();
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT canonical, aliases_json FROM kb_glossary_term ORDER BY updated_at DESC");
            for (Map<String, Object> row : rows) {
                String canonical = str(row.get("canonical"));
                List<String> aliases = parseAliases(row.get("aliases_json"));
                if (canonical.isEmpty() || aliases.isEmpty()) continue;

                // Bidirectional expansion: canonical -> aliases, alias -> canonical + sibling aliases
                addEntry(built, canonical, aliases);
                for (String alias : aliases) {
                    List<String> reverse = new ArrayList<>();
                    reverse.add(canonical);
                    for (String sib : aliases) {
                        if (!sib.equalsIgnoreCase(alias)) reverse.add(sib);
                    }
                    addEntry(built, alias, reverse);
                }
            }
        } catch (Exception ignored) { }
        Map<String, List<String>> frozen = Collections.unmodifiableMap(built);
        cache = new CachedSynonyms(frozen, now);
        return frozen;
    }

    public Map<String, Object> listTerms() {
        ensureTable();
        List<Map<String, Object>> items = new ArrayList<>();
        int customCount = 0;

        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id, canonical, aliases_json, category, updated_at FROM kb_glossary_term ORDER BY updated_at DESC");
            for (Map<String, Object> row : rows) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", str(row.get("id")));
                item.put("canonical", str(row.get("canonical")));
                item.put("aliases", parseAliases(row.get("aliases_json")));
                item.put("category", str(row.get("category")));
                item.put("builtin", false);
                item.put("updatedAt", row.get("updated_at"));
                items.add(item);
                customCount++;
            }
        } catch (Exception ignored) { }

        Map<String, List<String>> builtins = LocalQueryExpander.builtinSynonyms();
        int builtinCount = 0;
        for (Map.Entry<String, List<String>> entry : builtins.entrySet()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", "builtin-" + entry.getKey());
            item.put("canonical", entry.getKey());
            item.put("aliases", entry.getValue());
            item.put("category", "系统内置");
            item.put("builtin", true);
            item.put("updatedAt", null);
            items.add(item);
            builtinCount++;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("customCount", customCount);
        out.put("builtinCount", builtinCount);
        return out;
    }

    public Map<String, Object> saveTerm(Map<String, Object> body, Long userId) {
        ensureTable();
        if (body == null) throw new BusinessException("词条内容不能为空");
        String canonical = str(body.get("canonical"));
        if (canonical.isEmpty()) throw new BusinessException("标准术语不能为空");
        if (canonical.length() > 128) throw new BusinessException("标准术语过长（最多 128 字符）");

        List<String> aliases = normalizeAliasesInput(body.get("aliases"), canonical);
        if (aliases.isEmpty()) throw new BusinessException("请至少填写一个同义词或简称");

        String category = str(body.get("category"));
        if (category.length() > 64) category = category.substring(0, 64);

        String id = str(body.get("id"));
        boolean exists = false;
        if (!id.isEmpty() && !id.startsWith("builtin-")) {
            Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM kb_glossary_term WHERE id=?", Integer.class, id);
            exists = cnt != null && cnt > 0;
        }
        if (!exists) {
            id = "gls-" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        }

        try {
            String aliasesJson = mapper.writeValueAsString(aliases);
            if (exists) {
                jdbc.update("""
                        UPDATE kb_glossary_term
                        SET canonical=?, aliases_json=?, category=?, updated_by=?, updated_at=NOW()
                        WHERE id=?
                        """, canonical, aliasesJson, category.isEmpty() ? null : category, userId, id);
            } else {
                jdbc.update("""
                        INSERT INTO kb_glossary_term (id, canonical, aliases_json, category, updated_by)
                        VALUES (?, ?, ?, ?, ?)
                        """, id, canonical, aliasesJson, category.isEmpty() ? null : category, userId);
            }
        } catch (Exception e) {
            throw new BusinessException("保存术语词条失败: " + e.getMessage());
        }

        invalidateCache();

        Map<String, Object> saved = new LinkedHashMap<>();
        saved.put("id", id);
        saved.put("canonical", canonical);
        saved.put("aliases", aliases);
        saved.put("category", category);
        saved.put("builtin", false);
        return saved;
    }

    public void deleteTerm(String id) {
        ensureTable();
        if (id == null || id.isBlank() || id.startsWith("builtin-")) {
            throw new BusinessException("系统内置词条不支持删除");
        }
        jdbc.update("DELETE FROM kb_glossary_term WHERE id=?", id.trim());
        invalidateCache();
    }

    private void addEntry(Map<String, List<String>> target, String key, List<String> vals) {
        String normKey = key.trim().toLowerCase(Locale.ROOT);
        if (normKey.isEmpty()) return;
        Set<String> merged = new LinkedHashSet<>(target.getOrDefault(normKey, List.of()));
        for (String v : vals) {
            if (v != null && !v.isBlank() && !v.trim().equalsIgnoreCase(normKey)) {
                merged.add(v.trim());
            }
        }
        target.put(normKey, new ArrayList<>(merged));
    }

    private List<String> parseAliases(Object raw) {
        if (raw == null) return List.of();
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return List.of();
        try {
            List<String> list = mapper.readValue(s, new TypeReference<List<String>>() {});
            return list == null ? List.of() : list.stream()
                    .filter(x -> x != null && !x.isBlank())
                    .map(String::trim)
                    .toList();
        } catch (Exception e) {
            return Arrays.stream(s.split("[,，、;；\\n]+"))
                    .map(String::trim)
                    .filter(x -> !x.isEmpty())
                    .toList();
        }
    }

    private List<String> normalizeAliasesInput(Object raw, String canonical) {
        Set<String> out = new LinkedHashSet<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o != null) {
                    for (String part : String.valueOf(o).split("[,，、;；\\n]+")) {
                        String t = part.trim();
                        if (!t.isEmpty() && !t.equalsIgnoreCase(canonical)) out.add(t);
                    }
                }
            }
        } else if (raw != null) {
            for (String part : String.valueOf(raw).split("[,，、;；\\n]+")) {
                String t = part.trim();
                if (!t.isEmpty() && !t.equalsIgnoreCase(canonical)) out.add(t);
            }
        }
        return new ArrayList<>(out);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private record CachedSynonyms(Map<String, List<String>> map, long loadedAtMs) {}
}
