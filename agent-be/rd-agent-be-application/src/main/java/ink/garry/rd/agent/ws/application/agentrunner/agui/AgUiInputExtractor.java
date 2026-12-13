package ink.garry.rd.agent.ws.application.agentrunner.agui;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import ink.garry.rd.agent.ws.client.agent.agui.AgUiRunInput;
import ink.garry.rd.agent.ws.client.attachment.AttachmentRefParam;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把 AG-UI {@link AgUiRunInput} 归一成平台 invoke 参数。
 * <p>
 * 输入文本取最后一条 {@code user} 消息；附件支持两种形态：
 * <ul>
 *   <li>已上传引用：{@code forwardedProps.attachments[]} 带 {@code fileId}；</li>
 *   <li>内联多模态：消息 content 的 binary/image 块，或 {@code forwardedProps.attachments[]} /
 *       {@code forwardedProps.multimodal[]} 带 base64 {@code data}，由服务端上传 OSS。</li>
 * </ul>
 * 续传同时支持 AG-UI 中断恢复（{@code resume[]}）与 SSE 游标（{@code forwardedProps.lastEventId}）。
 */
public final class AgUiInputExtractor {

    private AgUiInputExtractor() {
    }

    /**
     * 归一化结果。
     *
     * @param threadId         AG-UI threadId（原样回传）
     * @param runId            AG-UI runId（可为空）
     * @param text             本轮用户文本
     * @param attachments      已上传附件引用
     * @param inlineAttachments 内联附件（base64，待服务端上传）
     * @param context          合并后的调用上下文
     * @param resumeItems      AG-UI 中断恢复项
     * @param resume           是否续传（中断恢复或 SSE 游标）
     * @param lastEventId      SSE 续传游标
     * @param operatorId       操作人
     */
    public record Extracted(String threadId, String runId, String text,
                            List<AttachmentRefParam> attachments, List<InlineAttachment> inlineAttachments,
                            Map<String, Object> context, List<AgUiRunInput.ResumeItem> resumeItems,
                            boolean resume, String lastEventId, String operatorId) {
    }

    /**
     * 内联附件（扩展字段传输）。
     *
     * @param name        文件名
     * @param mimeType    MIME
     * @param dataBase64  base64 内容
     */
    public record InlineAttachment(String name, String mimeType, String dataBase64) {
    }

    /**
     * 解析 AG-UI 输入；非法输入在进入 SSE 前抛业务异常。
     *
     * @param input  AG-UI 请求
     * @param mapper JSON
     * @return 归一化参数
     */
    public static Extracted extract(AgUiRunInput input, ObjectMapper mapper) {
        if (input == null) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "请求体不能为空");
        }
        Map<String, Object> forwarded = input.getForwardedProps() == null
                ? Map.of() : input.getForwardedProps();
        String lastEventId = str(forwarded.get("lastEventId"));

        List<InlineAttachment> inline = new ArrayList<>();
        String text = lastUserText(input.getMessages(), inline);
        List<AttachmentRefParam> attachments = new ArrayList<>();
        collectForwardedAttachments(forwarded.get("attachments"), attachments, inline, mapper);
        collectInlineList(forwarded.get("multimodal"), inline);

        List<AgUiRunInput.ResumeItem> resumeItems = input.getResume() == null
                ? List.of() : input.getResume();
        boolean sseResume = Boolean.TRUE.equals(forwarded.get("resume"))
                || (StrUtil.isNotBlank(lastEventId) && StrUtil.isBlank(text)
                && attachments.isEmpty() && inline.isEmpty() && resumeItems.isEmpty());
        boolean resume = !resumeItems.isEmpty() || sseResume;
        if (!resume && StrUtil.isBlank(text) && attachments.isEmpty() && inline.isEmpty()) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                    "开跑时 input/attachments 不能同时为空");
        }

        Map<String, Object> context = new LinkedHashMap<>();
        Object forwardedContext = forwarded.get("context");
        if (forwardedContext instanceof Map<?, ?> map) {
            map.forEach((k, v) -> context.put(String.valueOf(k), v));
        }
        if (input.getContext() != null) {
            for (AgUiRunInput.ContextItem item : input.getContext()) {
                if (item == null || StrUtil.isBlank(item.getDescription())) {
                    continue;
                }
                context.put(item.getDescription(), item.getValue());
            }
        }
        String operatorId = StrUtil.blankToDefault(str(forwarded.get("operatorId")), "system");
        return new Extracted(input.getThreadId(), input.getRunId(), text, attachments, inline,
                context, resumeItems, resume, lastEventId, operatorId);
    }

    private static String lastUserText(List<AgUiRunInput.Message> messages,
                                       List<InlineAttachment> inline) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            AgUiRunInput.Message message = messages.get(i);
            if (message == null || !"user".equalsIgnoreCase(message.getRole())) {
                continue;
            }
            collectInlineParts(message.getContent(), inline);
            String text = textOf(message.getContent());
            if (StrUtil.isNotBlank(text)) {
                return text;
            }
        }
        return null;
    }

    private static String textOf(Object content) {
        if (content == null) {
            return null;
        }
        if (content instanceof String text) {
            return text;
        }
        if (content instanceof Map<?, ?> map) {
            Object text = map.get("text");
            return text == null ? null : String.valueOf(text);
        }
        if (content instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (Object part : list) {
                if (part instanceof Map<?, ?> map && map.get("text") != null) {
                    sb.append(map.get("text"));
                }
            }
            return sb.toString();
        }
        return String.valueOf(content);
    }

    private static void collectInlineParts(Object content, List<InlineAttachment> out) {
        if (!(content instanceof List<?> list)) {
            return;
        }
        for (Object part : list) {
            if (!(part instanceof Map<?, ?> map)) {
                continue;
            }
            String type = str(map.get("type"));
            if (!"binary".equalsIgnoreCase(type) && !"image".equalsIgnoreCase(type)) {
                continue;
            }
            String data = firstNonBlank(str(map.get("data")), str(map.get("dataBase64")));
            if (StrUtil.isBlank(data)) {
                continue;
            }
            String mime = firstNonBlank(str(map.get("mimeType")), str(map.get("mediaType")),
                    "image".equalsIgnoreCase(type) ? "image/png" : null);
            String name = firstNonBlank(str(map.get("filename")), str(map.get("name")),
                    "inline-" + (out.size() + 1) + extensionOf(mime));
            out.add(new InlineAttachment(name, mime, data));
        }
    }

    private static void collectForwardedAttachments(Object raw, List<AttachmentRefParam> refs,
                                                    List<InlineAttachment> inline, ObjectMapper mapper) {
        if (raw == null) {
            return;
        }
        if (!(raw instanceof List<?> list)) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "attachments 格式不正确");
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "attachments 格式不正确");
            }
            String fileId = str(map.get("fileId"));
            if (StrUtil.isNotBlank(fileId)) {
                refs.add(mapper.convertValue(map, AttachmentRefParam.class));
                continue;
            }
            String data = firstNonBlank(str(map.get("data")), str(map.get("dataBase64")));
            if (StrUtil.isBlank(data)) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                        "attachments 项需包含 fileId 或 base64 data");
            }
            String mime = firstNonBlank(str(map.get("mimeType")), str(map.get("mediaType")));
            String name = firstNonBlank(str(map.get("filename")), str(map.get("name")),
                    "inline-" + (inline.size() + 1) + extensionOf(mime));
            inline.add(new InlineAttachment(name, mime, data));
        }
    }

    private static void collectInlineList(Object raw, List<InlineAttachment> inline) {
        if (raw == null) {
            return;
        }
        if (!(raw instanceof List<?> list)) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "multimodal 格式不正确");
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "multimodal 格式不正确");
            }
            String data = firstNonBlank(str(map.get("data")), str(map.get("dataBase64")));
            if (StrUtil.isBlank(data)) {
                continue;
            }
            String mime = firstNonBlank(str(map.get("mimeType")), str(map.get("mediaType")));
            String name = firstNonBlank(str(map.get("filename")), str(map.get("name")),
                    "inline-" + (inline.size() + 1) + extensionOf(mime));
            inline.add(new InlineAttachment(name, mime, data));
        }
    }

    private static String extensionOf(String mime) {
        if (mime == null) {
            return ".bin";
        }
        String lower = mime.toLowerCase();
        if (lower.startsWith("image/png")) {
            return ".png";
        }
        if (lower.startsWith("image/jpeg") || lower.startsWith("image/jpg")) {
            return ".jpg";
        }
        if (lower.startsWith("image/webp")) {
            return ".webp";
        }
        if (lower.startsWith("application/pdf")) {
            return ".pdf";
        }
        if (lower.startsWith("text/")) {
            return ".txt";
        }
        return ".bin";
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (StrUtil.isNotBlank(value)) {
                return value;
            }
        }
        return null;
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
