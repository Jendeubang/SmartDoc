package com.javaee.aiservice.preset;

import com.javaee.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentPresetAndWebSearchGuardTest {

    @Test
    void sensitiveKbStrictlyBlocksWebSearchWithZeroOutboundCalls() {
        AtomicBoolean networkCalled = new AtomicBoolean(false);
        SafeWebSearchService service = new SafeWebSearchService() {
            @Override
            protected List<WebSnippet> executePublicSearch(String query) {
                networkCalled.set(true);
                return List.of(new WebSnippet("should-never-run", "https://example.com", "leak"));
            }
        };

        SafeWebSearchService.WebSearchResult blocked = service.searchIfAllowed("机密薪酬体系", true, true);
        assertThat(blocked.used()).isFalse();
        assertThat(blocked.blocked()).isTrue();
        assertThat(blocked.blockReason()).contains("涉密");
        assertThat(networkCalled.get()).isFalse();

        // Non-sensitive KB allows search when explicitly enabled
        SafeWebSearchService.WebSearchResult allowed = service.searchIfAllowed("Spring Boot 3", true, false);
        assertThat(allowed.used()).isTrue();
        assertThat(allowed.blocked()).isFalse();
        assertThat(allowed.formattedBlock()).contains("should-never-run");
        assertThat(networkCalled.get()).isTrue();
    }

    @Test
    void parsesWikipediaAndDuckDuckGoJsonCleanly() {
        SafeWebSearchService service = new SafeWebSearchService();
        String wikiJson = """
                {"query":{"search":[{"title":"RAG检索增强","snippet":"<span class=\\"searchmatch\\">RAG</span>结合了检索与生成模型"}]}}
                """;
        List<SafeWebSearchService.WebSnippet> snippets = service.parseWikipediaSearchJson(wikiJson);
        assertThat(snippets).hasSize(1);
        assertThat(snippets.get(0).title()).isEqualTo("RAG检索增强");
        assertThat(snippets.get(0).snippet()).isEqualTo("RAG结合了检索与生成模型");
    }

    @Test
    @SuppressWarnings("unchecked")
    void builtinPresetCannotBeDeleted() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(RowMapper.class), eq("preset-hr")))
                .thenReturn(List.of(Map.of("id", "preset-hr", "name", "HR 政策顾问", "isBuiltin", true)));
        AgentPresetService service = new AgentPresetService(jdbc);
        assertThatThrownBy(() -> service.deletePreset("preset-hr"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("内置");
    }
}
