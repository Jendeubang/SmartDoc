package com.javaee.documentservice.service;

import com.javaee.common.exception.BusinessException;
import com.javaee.documentservice.dto.DocumentCreateDTO;
import com.javaee.documentservice.entity.Document;
import com.javaee.documentservice.mapper.DocumentMapper;
import com.javaee.documentservice.service.impl.DocumentServiceImpl;
import com.javaee.documentservice.util.DocumentHashUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DocumentDedupeTest {

    @Mock
    private DocumentMapper documentMapper;

    @InjectMocks
    private DocumentServiceImpl documentService;

    @Test
    void sha256NormalizesLineEndingsAndMatchesBytes() {
        String h1 = DocumentHashUtil.sha256Text("第一条\r\n第二条  ");
        String h2 = DocumentHashUtil.sha256Text("第一条\n第二条");
        assertNotNull(h1);
        assertEquals(64, h1.length());
        assertEquals(h1, h2);
        assertEquals(h1, DocumentHashUtil.sha256Bytes("第一条\n第二条".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void checkDuplicateAndCreateBlockIdenticalContentHashInSameKb() {
        String hash = DocumentHashUtil.sha256Text("年假制度正文内容 2026");
        Document existing = new Document();
        existing.setId("doc-existing-1");
        existing.setTitle("2026年假制度.md");
        existing.setKnowledgeBaseId("kb-hr");
        existing.setContentHash(hash);
        existing.setStatus("active");

        when(documentMapper.selectOne(any())).thenReturn(existing);
        when(documentMapper.selectByUserId(1L)).thenReturn(Collections.emptyList());

        Map<String, Object> check = documentService.checkDuplicate("kb-hr", hash, "年假制度副本.md", 1L);
        assertEquals(true, check.get("duplicate"));
        assertEquals("hash", check.get("matchType"));
        assertEquals("2026年假制度.md", check.get("existingTitle"));

        DocumentCreateDTO dto = new DocumentCreateDTO();
        dto.setTitle("年假制度副本.md");
        dto.setKnowledgeBaseId("kb-hr");
        dto.setContent("年假制度正文内容 2026");
        dto.setOverwrite(false);

        BusinessException ex = assertThrows(BusinessException.class, () -> documentService.create(dto, 1L));
        assertTrue(ex.getMessage().contains("SHA-256"));
    }
}
