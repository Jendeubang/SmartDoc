package com.javaee.documentservice.service;

import com.javaee.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.*;

class WebUrlIngestServiceTest {

    private final WebUrlIngestService service = new WebUrlIngestService();

    @Test
    void blocksPrivateAndLoopbackUrlsAgainstSsrf() throws Exception {
        assertThrows(BusinessException.class, () -> service.validatePublicUrl("http://localhost:8080/admin"));
        assertThrows(BusinessException.class, () -> service.validatePublicUrl("http://127.0.0.1/secret"));
        assertThrows(BusinessException.class, () -> service.validatePublicUrl("file:///etc/passwd"));
        assertThrows(BusinessException.class, () -> service.validatePublicUrl("http://169.254.169.254/latest/meta-data/"));
        assertThrows(BusinessException.class, () -> service.validateHostAddresses("internal.corp",
                new InetAddress[]{InetAddress.getByName("10.0.0.8")}));
        assertThrows(BusinessException.class, () -> service.validateHostAddresses("lan.corp",
                new InetAddress[]{InetAddress.getByName("192.168.1.5")}));
        assertThrows(BusinessException.class, () -> service.validateHostAddresses("cgnat.corp",
                new InetAddress[]{InetAddress.getByName("100.64.0.10")}));
        // Public IP passes host check
        assertDoesNotThrow(() -> service.validateHostAddresses("example.com",
                new InetAddress[]{InetAddress.getByName("93.184.216.34")}));
    }

    @Test
    void extractsCleanTextAndDecodedTitleFromHtml() {
        String html = """
                <html>
                  <head>
                    <title>SmartDoc &amp; 企业知识库指南</title>
                    <style>body { color: red; }</style>
                    <script>alert('xss')</script>
                  </head>
                  <body>
                    <h1>第一章 总则</h1>
                    <p>本规范适用于全体研发与产品成员，包含&nbsp;AI 检索与文档治理流程。</p>
                    <p>支持混合部署 &mdash; 涉密内容仅走本地 qwen2.5:3b 模型。</p>
                  </body>
                </html>
                """;
        WebUrlIngestService.ExtractedPage page = service.extractWebPage(html, "https://example.com/guide");
        assertEquals("SmartDoc & 企业知识库指南", page.title());
        assertTrue(page.content().contains("来源网页: https://example.com/guide"));
        assertTrue(page.content().contains("第一章 总则"));
        assertTrue(page.content().contains("涉密内容仅走本地 qwen2.5:3b 模型"));
        assertFalse(page.content().contains("alert('xss')"));
        assertFalse(page.content().contains("color: red"));
    }
}
