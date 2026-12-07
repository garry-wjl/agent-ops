package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Skill 文件树指纹：决定桥是否需要重启引擎。
 * <p>
 * 必须只覆盖技能目录、与文件写入顺序无关，且无技能时给出稳定空值，
 * 否则会每轮重启引擎或该重启时不重启。
 */
class AcpSkillStampTest {

    private static final List<String> PREFIXES = List.of(".opencode/skill/");

    @Test
    @DisplayName("只统计技能目录，平台文件变化不影响指纹")
    void stamp_ignoresNonSkillFiles() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(".opencode/skill/SK1/SKILL.md", "# root");
        files.put(".agentops-prompt.txt", "turn-1");
        files.put("opencode.json", "{\"model\":\"a\"}");

        String first = AcpAgentEngine.skillStamp(files, PREFIXES);

        files.put(".agentops-prompt.txt", "turn-2");
        files.put("opencode.json", "{\"model\":\"b\"}");

        assertThat(AcpAgentEngine.skillStamp(files, PREFIXES)).isEqualTo(first);
    }

    @Test
    @DisplayName("技能文件写入顺序不影响指纹")
    void stamp_isOrderIndependent() {
        Map<String, String> first = new LinkedHashMap<>();
        first.put(".opencode/skill/SK1/SKILL.md", "# root");
        first.put(".opencode/skill/SK1/references/guide.md", "# guide");

        Map<String, String> second = new LinkedHashMap<>();
        second.put(".opencode/skill/SK1/references/guide.md", "# guide");
        second.put(".opencode/skill/SK1/SKILL.md", "# root");

        assertThat(AcpAgentEngine.skillStamp(first, PREFIXES))
                .isEqualTo(AcpAgentEngine.skillStamp(second, PREFIXES));
    }

    @Test
    @DisplayName("附件内容或路径变化都会改变指纹")
    void stamp_changesWithSkillContent() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(".opencode/skill/SK1/SKILL.md", "# root");
        files.put(".opencode/skill/SK1/references/guide.md", "# guide");
        String before = AcpAgentEngine.skillStamp(files, PREFIXES);

        files.put(".opencode/skill/SK1/references/guide.md", "# guide v2");
        String contentChanged = AcpAgentEngine.skillStamp(files, PREFIXES);

        files.put(".opencode/skill/SK1/references/extra.md", "# extra");
        String fileAdded = AcpAgentEngine.skillStamp(files, PREFIXES);

        assertThat(before).isNotBlank();
        assertThat(contentChanged).isNotEqualTo(before);
        assertThat(fileAdded).isNotEqualTo(contentChanged);
    }

    @Test
    @DisplayName("无技能或无前缀时返回空串，桥不会因空技能反复重启")
    void stamp_isEmptyWithoutSkills() {
        assertThat(AcpAgentEngine.skillStamp(Map.of(), PREFIXES)).isEmpty();
        assertThat(AcpAgentEngine.skillStamp(Map.of(".agentops-prompt.txt", "x"), PREFIXES)).isEmpty();
        assertThat(AcpAgentEngine.skillStamp(Map.of(".opencode/skill/SK1/SKILL.md", "x"), List.of()))
                .isEmpty();
    }
}
