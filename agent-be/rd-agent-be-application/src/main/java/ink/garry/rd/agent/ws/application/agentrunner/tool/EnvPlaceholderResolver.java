package ink.garry.rd.agent.ws.application.agentrunner.tool;

import cn.hutool.core.util.StrUtil;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * FunctionCall 出站字段的 env 占位符解析：{@code {env:NAME}}。
 * <p>
 * {@code NAME} 为 POSIX 环境变量名；值取当轮 header→env 映射结果（与沙箱进程同一份 env）。
 * 未命中时替换为空串，让请求头按既有「空值省略」规则处理，避免把占位符原文发给目标接口。
 * <p>
 * 仅用于工具调用时装配 header / body，不参与工具元数据落库与 schema 展示。
 */
public final class EnvPlaceholderResolver {

    /** 占位符：{env:ENV_NAME}，NAME 限 POSIX 环境变量名；兼容 shell 风格 ${env:NAME}。 */
    private static final Pattern PLACEHOLDER =
            Pattern.compile("\\$?\\{env:([A-Za-z_][A-Za-z0-9_]*)}");

    private EnvPlaceholderResolver() {
    }

    /**
     * 解析文本中的全部 {@code {env:NAME}}。
     *
     * @param text 原始文本（可空）
     * @param env  当轮环境变量（可空）
     * @return 解析后的文本；无占位符或 text 为空时原样返回
     */
    public static String resolve(String text, Map<String, String> env) {
        if (StrUtil.isEmpty(text) || !text.contains("{env:")) {
            return text;
        }
        Matcher matcher = PLACEHOLDER.matcher(text);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value = env == null ? null : env.get(matcher.group(1));
            matcher.appendReplacement(out, Matcher.quoteReplacement(value == null ? "" : value));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /**
     * 解析 JSON 文本中的全部 {@code {env:NAME}}，与 {@link #resolve} 的区别是会把 env 值按 JSON 字符串
     * 转义后再替换，避免值里含 {@code "}、{@code \} 或换行时破坏请求体 JSON 结构。
     *
     * @param json 原始 JSON 文本（可空）
     * @param env  当轮环境变量（可空）
     * @return 解析后的 JSON 文本；无占位符或 json 为空时原样返回
     */
    public static String resolveJson(String json, Map<String, String> env) {
        if (StrUtil.isEmpty(json) || !json.contains("{env:")) {
            return json;
        }
        Matcher matcher = PLACEHOLDER.matcher(json);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value = env == null ? null : env.get(matcher.group(1));
            matcher.appendReplacement(out, Matcher.quoteReplacement(jsonEscape(value == null ? "" : value)));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /** 最小 JSON 字符串转义：反斜杠、双引号与常见控制字符。 */
    private static String jsonEscape(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
