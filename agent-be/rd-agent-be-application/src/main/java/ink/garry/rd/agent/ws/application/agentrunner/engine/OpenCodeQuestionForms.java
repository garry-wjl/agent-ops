package ink.garry.rd.agent.ws.application.agentrunner.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenCode v2.4 {@code form.created} / Form.Info ↔ 平台 {@code user_input} 表单互转。
 */
final class OpenCodeQuestionForms {

    private OpenCodeQuestionForms() {
    }

    /**
     * @param form OpenCode Form.Info（含 id/sessionID/title/fields）
     * @return 平台 form（title + fields），并带上回写所需的元数据
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> toForm(Map<String, Object> form) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (form == null) {
            out.put("title", "需要您的确认");
            out.put("fields", List.of());
            return out;
        }
        String title = str(form.get("title"));
        out.put("title", title.isBlank() ? "需要您的确认" : title);
        List<Map<String, Object>> fields = new ArrayList<>();
        Object rawFields = form.get("fields");
        if (rawFields instanceof List<?> list) {
            for (Object raw : list) {
                if (!(raw instanceof Map<?, ?> item)) {
                    continue;
                }
                Map<String, Object> f = (Map<String, Object>) item;
                String key = firstNonBlank(str(f.get("key")), str(f.get("name")));
                if (key.isBlank()) {
                    continue;
                }
                Map<String, Object> field = new LinkedHashMap<>();
                field.put("name", key);
                field.put("label", firstNonBlank(str(f.get("title")), str(f.get("label")), key));
                String desc = str(f.get("description"));
                if (!desc.isBlank()) {
                    field.put("description", desc);
                }
                if (Boolean.TRUE.equals(f.get("required"))) {
                    field.put("required", true);
                }
                String type = str(f.get("type")).toLowerCase();
                List<Map<String, Object>> options = normalizeOptions(f.get("options"));
                switch (type) {
                    case "multiselect" -> {
                        field.put("type", "multi_enum");
                        field.put("options", options);
                    }
                    case "boolean" -> field.put("type", "boolean");
                    case "number", "integer" -> field.put("type", "number");
                    default -> {
                        if (!options.isEmpty()) {
                            field.put("type", "enum");
                            field.put("options", options);
                        } else {
                            field.put("type", "string");
                        }
                    }
                }
                if (f.get("default") != null) {
                    field.put("default", f.get("default"));
                }
                String placeholder = str(f.get("placeholder"));
                if (!placeholder.isBlank()) {
                    field.put("placeholder", placeholder);
                }
                fields.add(field);
            }
        }
        out.put("fields", fields);
        out.put("_opencodeFormId", str(form.get("id")));
        out.put("_opencodeSessionId", str(form.get("sessionID")));
        return out;
    }

    /**
     * 兼容旧 question.asked 形状（questions 数组）。
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> toForm(String questionId, List<?> questions) {
        Map<String, Object> fake = new LinkedHashMap<>();
        fake.put("id", questionId == null ? "" : questionId);
        fake.put("title", "需要您的确认");
        List<Map<String, Object>> fields = new ArrayList<>();
        if (questions != null) {
            for (int i = 0; i < questions.size(); i++) {
                Object raw = questions.get(i);
                if (!(raw instanceof Map<?, ?> item)) {
                    continue;
                }
                Map<String, Object> q = (Map<String, Object>) item;
                Map<String, Object> field = new LinkedHashMap<>();
                field.put("key", "q" + i);
                field.put("title", firstNonBlank(str(q.get("question")), str(q.get("header")), "问题 " + (i + 1)));
                field.put("required", true);
                boolean multiple = Boolean.TRUE.equals(q.get("multiple"));
                List<Map<String, Object>> options = normalizeOptions(q.get("options"));
                if (options.isEmpty()) {
                    field.put("type", "string");
                } else if (multiple) {
                    field.put("type", "multiselect");
                    field.put("options", options);
                } else {
                    field.put("type", "string");
                    field.put("options", options);
                }
                fields.add(field);
                if (i == 0) {
                    String header = str(q.get("header"));
                    if (!header.isBlank()) {
                        fake.put("title", header);
                    }
                }
            }
        }
        fake.put("fields", fields);
        return toForm(fake);
    }

    /**
     * 把用户提交的 values 还原成 OpenCode Form.Answer（字段 key → 值）。
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> toAnswer(Map<String, Object> form, Map<String, Object> values) {
        Map<String, Object> answer = new LinkedHashMap<>();
        if (form == null) {
            return answer;
        }
        Object rawFields = form.get("fields");
        Map<String, Object> vals = values == null ? Map.of() : values;
        if (!(rawFields instanceof List<?> fields)) {
            answer.putAll(vals);
            return answer;
        }
        for (Object raw : fields) {
            if (!(raw instanceof Map<?, ?> field)) {
                continue;
            }
            String name = str(field.get("name"));
            if (name.isBlank()) {
                continue;
            }
            if (vals.containsKey(name)) {
                answer.put(name, vals.get(name));
            }
        }
        return answer;
    }

    /** @deprecated 旧 question answers 形状；保留给单测兼容 */
    static List<List<String>> toAnswers(Map<String, Object> form, Map<String, Object> values) {
        Map<String, Object> answer = toAnswer(form, values);
        List<List<String>> out = new ArrayList<>();
        Object rawFields = form == null ? null : form.get("fields");
        if (!(rawFields instanceof List<?> fields)) {
            return out;
        }
        for (Object raw : fields) {
            if (!(raw instanceof Map<?, ?> field)) {
                out.add(List.of());
                continue;
            }
            Object value = answer.get(str(field.get("name")));
            out.add(valueToAnswerList(value));
        }
        return out;
    }

    static String formIdOf(Map<String, Object> form) {
        return form == null ? "" : str(form.get("_opencodeFormId"));
    }

    static String sessionIdOf(Map<String, Object> form) {
        return form == null ? "" : str(form.get("_opencodeSessionId"));
    }

    /** @deprecated 使用 {@link #formIdOf} */
    static String questionIdOf(Map<String, Object> form) {
        return formIdOf(form);
    }

    private static List<String> valueToAnswerList(Object value) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    out.add(String.valueOf(item));
                }
            }
            return out;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? List.of() : List.of(s);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> normalizeOptions(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(raw instanceof List<?> list)) {
            return out;
        }
        for (Object item : list) {
            if (item instanceof String s) {
                if (!s.isBlank()) {
                    Map<String, Object> opt = new LinkedHashMap<>();
                    opt.put("value", s);
                    opt.put("label", s);
                    out.add(opt);
                }
                continue;
            }
            if (item instanceof Map<?, ?> map) {
                Map<String, Object> m = (Map<String, Object>) map;
                String label = firstNonBlank(str(m.get("label")), str(m.get("value")), str(m.get("id")));
                if (label.isBlank()) {
                    continue;
                }
                String value = firstNonBlank(str(m.get("value")), label);
                Map<String, Object> opt = new LinkedHashMap<>();
                opt.put("value", value);
                opt.put("label", label);
                out.add(opt);
            }
        }
        return out;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String firstNonBlank(String... parts) {
        if (parts == null) {
            return "";
        }
        for (String p : parts) {
            if (p != null && !p.isBlank()) {
                return p;
            }
        }
        return "";
    }
}
