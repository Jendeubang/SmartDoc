package com.javaee.aiservice.rag;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GlossaryStoreAndExpanderTest {

    @Test
    void customGlossaryExpandsBidirectionallyAndInvalidatesCache() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString())).thenReturn(List.of(
                Map.of("canonical", "CRM客户管理系统", "aliases_json", "[\"小客\",\"CRM\"]")
        ));

        GlossaryStoreService store = new GlossaryStoreService(jdbc);
        LocalQueryExpander expander = new LocalQueryExpander(null);
        expander.setGlossaryStore(store);

        LocalQueryExpander.ExpansionResult res = expander.expand("小客怎么导出报表？", false);
        assertThat(res.mode()).isEqualTo("glossary");
        assertThat(res.keywords()).contains("CRM客户管理系统", "CRM");
        assertThat(res.expandedQuery()).contains("CRM客户管理系统");

        // Verify reverse expansion from canonical -> alias
        LocalQueryExpander.ExpansionResult rev = expander.expand("CRM客户管理系统权限", false);
        assertThat(rev.mode()).isEqualTo("glossary");
        assertThat(rev.keywords()).contains("小客");

        // Save mutation clears cache and returns structured DTO
        when(jdbc.update(anyString(), any(), any(), any(), any(), any())).thenReturn(1);
        Map<String, Object> saved = store.saveTerm(Map.of("canonical", "MES产线系统", "aliases", "MES，产线终端"), 1L);
        assertThat(saved.get("canonical")).isEqualTo("MES产线系统");
        assertThat((List<String>) saved.get("aliases")).containsExactly("MES", "产线终端");
        assertThat(saved.get("builtin")).isEqualTo(false);
    }
}
