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
 * 输入文本取最后一条 {@code user} 消息；附件/操作人/续传等平台能力通过
 * {@code forwardedProps} 透传，避免丢失既有 invoke 能力。
 */
public final class AgUiInputExtractor {

    private AgUiInputExtractor() {
    }

    /**
     * 归一化结果。
     *
     * @param threadId    AG-UI threadId（原样回传）
     * @param runId       AG-UI runId（可为空）
     * @param text        本轮用户文本
     * @param attachments 附件引用（forwardedProps.attachments）
     * @param context     合并后的调用上下文
     * @param resume      是否续传
     * @param lastEventId 续传游标
     * @param operatorId  操作人
     */
    public record Extracted(String threadId, String runId, String text,
                            List<AttachmentRefParam> attachments, Map<String, Object> context,
                            boolean resume, String lastEventId, String operatorId) {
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
        String text = lastUserText(input.getMessages());
        List<AttachmentRefParam> attachments = attachments(forwarded.get("attachments"), mapper);
        boolean resume = Boolean.TRUE.equals(forwarded.get("resume"))
                || (StrUtil.isNotBlank(lastEventId) && StrUtil.isBlank(text) && attachments.isEmpty());
        if (!resume && StrUtil.isBlank(text) && attachments.isEmpty()) {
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
        return new Extracted(input.getThreadId(), input.getRunId(), text, attachments, context,
                resume, lastEventId, operatorId);
    }

    private static String lastUserText(List<AgUiRunInput.Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            AgUiRunInput.Message message = messages.get(i);
            if (message == null || !"user".equalsIgnoreCase(message.getRole())) {
                continue;
            }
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

    private static List<AttachmentRefParam> attachments(Object raw, ObjectMapper mapper) {
        if (raw == null) {
            return List.of();
        }
        try {
            List<AttachmentRefParam> list = mapper.convertValue(raw,
                    new TypeReference<List<AttachmentRefParam>>() {
                    });
            return list == null ? List.of() : new ArrayList<>(list);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "attachments 格式不正确");
        }
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
