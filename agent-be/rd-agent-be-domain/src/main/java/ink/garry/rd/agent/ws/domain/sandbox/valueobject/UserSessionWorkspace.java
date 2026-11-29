package ink.garry.rd.agent.ws.domain.sandbox.valueobject;

/**
 * OpenCode 会话目录在对象存储上的前缀。
 * <p>
 * 形式为 {@code {workspaceNum}/{userId}/{sessionNum}}。同一用户的不同会话各用各的目录。
 */
public final class UserSessionWorkspace {

    private UserSessionWorkspace() {
    }

    /**
     * @param workspaceNum 工作空间编号
     * @param userId       当前用户
     * @param sessionNum   会话编号
     * @return 不含首尾斜杠的目录前缀
     */
    public static String subPath(String workspaceNum, String userId, String sessionNum) {
        return segment(workspaceNum, "workspaceNum")
                + "/" + segment(userId, "userId")
                + "/" + segment(sessionNum, "sessionNum");
    }

    private static String segment(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        String value = raw.trim();
        if (value.contains("/") || value.contains("\\") || value.contains("..") || value.contains("\0")) {
            throw new IllegalArgumentException(name + " 含非法路径字符");
        }
        return value;
    }
}
