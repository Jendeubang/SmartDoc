package com.javaee.aiservice.service;

import com.javaee.aiservice.agent.ChatService;
import com.javaee.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Hybrid meeting recording transcription + structured minutes service:
 * - Supports local intranet faster-whisper sidecar + local Ollama qwen2.5:3b (0 cloud egress)
 * - Supports DashScope Qwen ASR + DeepSeek cloud mode for non-sensitive meetings
 */
@Service
public class SpeechTranscriptionService {
    private final ChatService chatService;

    @Autowired(required = false)
    private HybridRoutingService hybridRouting;

    @Autowired(required = false)
    private KbChatService kbChatService;

    @Value("${spring.ai.dashscope.api-key:}")
    private String dashScopeApiKey;
    @Value("${ai.dashscope-asr.base-url:https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions}")
    private String dashScopeAsrUrl;
    @Value("${ai.dashscope-asr.model:qwen3-asr-flash}")
    private String dashScopeAsrModel;
    @Value("${ai.dashscope-asr.max-inline-bytes:7340032}")
    private long maxInlineBytes;

    @Value("${smartdoc.local-asr.enabled:false}")
    private boolean localAsrEnabled;
    @Value("${smartdoc.local-asr.url:http://asr:9000/v1/audio/transcriptions}")
    private String localAsrUrl;

    public SpeechTranscriptionService(ChatService chatService) {
        this.chatService = chatService;
    }

    public MeetingMinutes transcribeAndSummarize(MultipartFile audio, String title, String language) {
        return transcribeAndSummarize(audio, title, language, false);
    }

    public MeetingMinutes transcribeAndSummarize(MultipartFile audio, String title, String language, boolean forceLocal) {
        if (audio == null || audio.isEmpty()) throw new IllegalArgumentException("请上传录音文件");
        boolean useLocal = forceLocal || localAsrEnabled || isCloudDisabled();

        String transcript;
        String asrModel;
        if (useLocal) {
            transcript = transcribeWithLocalWhisper(audio, language);
            asrModel = "local-faster-whisper";
        } else {
            if (dashScopeApiKey == null || dashScopeApiKey.isBlank()) {
                throw new IllegalStateException("录音转写尚未配置。请在 .env 中填写 DASHSCOPE_API_KEY，或启用本地 Whisper ASR Sidecar（--profile asr）。");
            }
            if (audio.getSize() > maxInlineBytes) {
                throw new IllegalArgumentException("当前 DashScope 直传模式仅支持约 7MB 以内的录音（建议 5 分钟内）。更长录音请启用本地 Whisper ASR 模式。");
            }
            transcript = transcribeWithDashScope(audio, language);
            asrModel = dashScopeAsrModel;
        }

        if (transcript.isBlank()) throw new IllegalStateException("未返回可用转写文字，请检查录音格式或语言设置");
        String meetingTitle = title == null || title.isBlank() ? "会议纪要" : title.trim();
        String prompt = "你是专业会议秘书。根据以下会议录音转写生成《" + meetingTitle + "》。"
                + "不得编造转写中没有出现的事实、时间、负责人或结论；不确定的信息请写‘待确认’。"
                + "使用清晰的 Markdown，严格包含：\n# " + meetingTitle
                + "\n## 会议摘要\n## 关键讨论\n## 决策事项\n## 待办事项（用表格：事项｜负责人｜截止时间｜状态）\n## 风险与待确认事项\n\n会议转写：\n" + transcript;

        String minutes;
        if (useLocal) {
            if (kbChatService == null || hybridRouting == null) {
                throw new BusinessException("本地会议纪要推理服务未初始化，已阻止涉密录音回退云端");
            }
            minutes = kbChatService.callLocalChatDirect(hybridRouting.getConfig(), prompt);
        } else {
            minutes = chatService.callChatApiWithModelCode(prompt, "deepseek-chat");
        }
        return new MeetingMinutes(transcript, minutes, asrModel);
    }

    @SuppressWarnings("unchecked")
    private String transcribeWithLocalWhisper(MultipartFile audio, String language) {
        if (!HybridRoutingService.isLocalEndpoint(localAsrUrl)) {
            throw new BusinessException("本地 ASR 地址非内网地址，已阻止涉密录音出域：" + localAsrUrl);
        }
        try {
            byte[] bytes = audio.getBytes();
            String filename = audio.getOriginalFilename() == null || audio.getOriginalFilename().isBlank()
                    ? "meeting.mp3" : audio.getOriginalFilename();
            ByteArrayResource resource = new ByteArrayResource(bytes) {
                @Override
                public String getFilename() {
                    return filename;
                }
            };
            MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
            form.add("file", resource);
            form.add("model", "whisper-1");
            if (language != null && !language.isBlank()) form.add("language", language);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.MULTIPART_FORM_DATA);
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(Duration.ofSeconds(10));
            factory.setReadTimeout(Duration.ofMinutes(5));
            ResponseEntity<Map> resp = new RestTemplate(factory).postForEntity(
                    localAsrUrl, new HttpEntity<>(form, headers), Map.class);
            Map<String, Object> body = resp.getBody();
            if (body != null && body.get("text") != null) {
                return String.valueOf(body.get("text")).trim();
            }
            throw new IllegalStateException("本地 Whisper ASR 返回为空");
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("本地 Whisper ASR 服务不可用，已阻止涉密录音回退云端：" + rootMessage(e));
        }
    }

    private boolean isCloudDisabled() {
        if (hybridRouting == null) return false;
        try {
            return !Boolean.TRUE.equals(hybridRouting.getConfig().get("cloudEnabled"));
        } catch (Exception e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private String transcribeWithDashScope(MultipartFile audio, String language) {
        try {
            String mime = audio.getContentType() == null || audio.getContentType().isBlank() ? "audio/mpeg" : audio.getContentType();
            String dataUri = "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(audio.getBytes());
            Map<String, Object> inputAudio = Map.of("data", dataUri);
            Map<String, Object> content = Map.of("type", "input_audio", "input_audio", inputAudio);
            Map<String, Object> message = Map.of("role", "user", "content", List.of(content));
            Map<String, Object> options = new HashMap<>();
            options.put("enable_itn", false);
            if (language != null && !language.isBlank() && !"auto".equalsIgnoreCase(language)) options.put("language", language);
            Map<String, Object> body = new HashMap<>();
            body.put("model", dashScopeAsrModel); body.put("messages", List.of(message)); body.put("stream", false); body.put("asr_options", options);

            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(Duration.ofSeconds(20)); factory.setReadTimeout(Duration.ofMinutes(3));
            Map<String, Object> response = RestClient.builder().requestFactory(factory).build().post().uri(dashScopeAsrUrl)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + dashScopeApiKey).contentType(MediaType.APPLICATION_JSON)
                    .body(body).retrieve().body(Map.class);
            return extractTranscript(response);
        } catch (IOException e) { throw new IllegalStateException("无法读取录音文件", e); }
        catch (Exception e) { throw new IllegalStateException("DashScope 录音转写失败：" + rootMessage(e), e); }
    }

    @SuppressWarnings("unchecked")
    private String extractTranscript(Map<String, Object> response) {
        if (response == null) return "";
        Object choices = response.get("choices");
        if (choices instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> choice) {
            Object message = choice.get("message");
            if (message instanceof Map<?, ?> messageMap && messageMap.get("content") != null) return String.valueOf(messageMap.get("content")).trim();
        }
        Object output = response.get("output");
        if (output instanceof Map<?, ?> outputMap && outputMap.get("text") != null) return String.valueOf(outputMap.get("text")).trim();
        if (response.get("text") != null) return String.valueOf(response.get("text")).trim();
        throw new IllegalStateException("DashScope 响应中未找到转写文本");
    }

    private String rootMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) current = current.getCause();
        return current.getMessage() == null ? error.getClass().getSimpleName() : current.getMessage();
    }

    public record MeetingMinutes(String transcript, String minutes, String asrModel) {}
}
