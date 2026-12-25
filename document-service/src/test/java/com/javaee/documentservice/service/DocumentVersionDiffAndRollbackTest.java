package com.javaee.documentservice.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.common.exception.BusinessException;
import com.javaee.documentservice.controller.DocumentReviewController;
import com.javaee.documentservice.entity.Document;
import com.javaee.documentservice.entity.DocumentVersion;
import com.javaee.documentservice.mapper.DocumentMapper;
import com.javaee.documentservice.mapper.DocumentSuggestionMapper;
import com.javaee.documentservice.mapper.DocumentVersionMapper;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.impl.DocumentServiceImpl;
import com.javaee.documentservice.vo.DocumentVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class DocumentVersionDiffAndRollbackTest {

    private DocumentMapper documentMapper;
    private DocumentVersionMapper versionMapper;
    private DocumentContentService contentService;
    private DocumentAccessService accessService;
    private DocumentGovernanceService governanceService;
    private DocumentServiceImpl documentService;

    @BeforeEach
    void setUp() {
        documentMapper = mock(DocumentMapper.class);
        versionMapper = mock(DocumentVersionMapper.class);
        contentService = mock(DocumentContentService.class);
        accessService = mock(DocumentAccessService.class);
        governanceService = mock(DocumentGovernanceService.class);
        documentService = new DocumentServiceImpl();
        ReflectionTestUtils.setField(documentService, "documentMapper", documentMapper);
        ReflectionTestUtils.setField(documentService, "documentVersionMapper", versionMapper);
        ReflectionTestUtils.setField(documentService, "documentContentService", contentService);
        ReflectionTestUtils.setField(documentService, "documentAccessService", accessService);
        ReflectionTestUtils.setField(documentService, "governanceService", governanceService);
        ReflectionTestUtils.setField(documentService, "objectMapper", new ObjectMapper());
    }

    @Test
    void restoreVersionWritesToObjectKeyUpdatesHashAndCreatesNewVersionSnapshot() {
        Document doc = new Document();
        doc.setId("doc-100");
        doc.setTitle("差旅报销标准 v2");
        doc.setUserId(1L);
        doc.setBucketName("user-1");
        doc.setObjectName("document-content/file-100.txt");
        doc.setVersion(2);
        doc.setStatus("active");

        DocumentVersion v1 = new DocumentVersion();
        v1.setDocumentId("doc-100");
        v1.setVersionNumber(1);
        v1.setTitle("差旅报销标准 v1");
        v1.setContent("一线城市住宿标准 500 元/晚");

        when(documentMapper.selectById("doc-100")).thenReturn(doc);
        when(governanceService.isInReview("doc-100")).thenReturn(false);
        when(versionMapper.selectByDocumentIdAndVersion("doc-100", 1)).thenReturn(v1);
        when(versionMapper.selectByDocumentIdAndVersion("doc-100", 2)).thenReturn(new DocumentVersion());

        DocumentVO restored = documentService.restoreVersion("doc-100", 1, 1L);

        assertThat(restored.getVersion()).isEqualTo(3);
        assertThat(restored.getTitle()).isEqualTo("差旅报销标准 v1");
        assertThat(restored.getContent()).isEqualTo("一线城市住宿标准 500 元/晚");
        assertThat(restored.getContentHash()).isNotBlank();
        verify(contentService).saveContentByKey("document-content/file-100.txt", "user-1", "一线城市住宿标准 500 元/晚");
        verify(versionMapper).insert(argThat(v -> v.getVersionNumber() == 3 && v.getChangeLog().contains("v1")));
    }

    @Test
    void restoreVersionBlockedWhileDocumentInReview() {
        Document doc = new Document();
        doc.setId("doc-in-review");
        doc.setUserId(1L);
        doc.setVersion(2);
        when(documentMapper.selectById("doc-in-review")).thenReturn(doc);
        when(governanceService.isInReview("doc-in-review")).thenReturn(true);

        assertThrows(BusinessException.class, () -> documentService.restoreVersion("doc-in-review", 1, 1L));
    }

    @Test
    @SuppressWarnings("unchecked")
    void versionDiffComputesLineLevelAdditionsAndRemovals() {
        RequestUserContext userCtx = mock(RequestUserContext.class);
        when(userCtx.getRequiredUserId()).thenReturn(1L);
        Document doc = new Document();
        doc.setId("doc-diff");
        doc.setUserId(1L);
        when(documentMapper.selectById("doc-diff")).thenReturn(doc);

        DocumentVersion v1 = new DocumentVersion();
        v1.setVersionNumber(1);
        v1.setTitle("制度 v1");
        v1.setContent("第一条 总则\n第二条 住宿费500元\n第三条 附则");

        DocumentVersion v2 = new DocumentVersion();
        v2.setVersionNumber(2);
        v2.setTitle("制度 v2");
        v2.setContent("第一条 总则\n第二条 住宿费600元\n第三条 附则\n第四条 补充说明");

        when(versionMapper.selectByDocumentIdAndVersion("doc-diff", 1)).thenReturn(v1);
        when(versionMapper.selectByDocumentIdAndVersion("doc-diff", 2)).thenReturn(v2);

        DocumentReviewController controller = new DocumentReviewController(
                documentMapper, versionMapper, mock(DocumentSuggestionMapper.class),
                accessService, documentService, userCtx, mock(AuditService.class));

        Map<String, Object> diff = controller.versionDiff("doc-diff", 1, 2).getData();
        assertThat(diff.get("addedLines")).isEqualTo(2);
        assertThat(diff.get("removedLines")).isEqualTo(1);
        assertThat(diff.get("fromTitle")).isEqualTo("制度 v1");
        assertThat(diff.get("toTitle")).isEqualTo("制度 v2");
        List<Map<String, Object>> changes = (List<Map<String, Object>>) diff.get("changes");
        assertThat(changes).anyMatch(c -> "removed".equals(c.get("type")) && String.valueOf(c.get("content")).contains("500"));
        assertThat(changes).anyMatch(c -> "added".equals(c.get("type")) && String.valueOf(c.get("content")).contains("600"));
    }
}
