package com.javaee.aiservice.service;

import com.javaee.aiservice.agent.ChatService;
import com.javaee.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class SpeechTranscriptionLocalGuardTest {

    @Test
    void forceLocalAsrRejectsPublicUrlAndNeverCallsCloudLlm() {
        ChatService cloudChat = mock(ChatService.class);
        SpeechTranscriptionService service = new SpeechTranscriptionService(cloudChat);
        ReflectionTestUtils.setField(service, "localAsrUrl", "https://api.openai.com/v1/audio/transcriptions");

        MockMultipartFile audio = new MockMultipartFile("file", "secret-meeting.mp3", "audio/mpeg", "fake-audio".getBytes());

        assertThatThrownBy(() -> service.transcribeAndSummarize(audio, "绝密研发周会", "zh", true))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("非内网地址");
        verifyNoInteractions(cloudChat);
    }
}
