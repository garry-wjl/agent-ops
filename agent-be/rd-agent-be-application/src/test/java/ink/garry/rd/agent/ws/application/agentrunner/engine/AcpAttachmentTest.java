package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AcpAttachmentTest {

    @Test
    @DisplayName("附件文件名按 fileId 哈希确定性生成，不同文件不重名")
    void attachmentFileName_isDeterministic() {
        String first = AcpAgentEngine.attachmentFileName("attachments/a.png", "image/png");
        String second = AcpAgentEngine.attachmentFileName("attachments/a.png", "image/png");
        String other = AcpAgentEngine.attachmentFileName("attachments/b.png", "image/png");

        assertThat(first).isEqualTo(second).matches("[0-9a-f]{32}\\.png");
        assertThat(other).isNotEqualTo(first);
    }

    @Test
    @DisplayName("扩展名按 MIME 推断，未知图片类型用子类型，非图片回退 bin")
    void attachmentExtension_mapsMimeTypes() {
        assertThat(AcpAgentEngine.attachmentExtension(null)).isEqualTo("png");
        assertThat(AcpAgentEngine.attachmentExtension("image/jpeg")).isEqualTo("jpg");
        assertThat(AcpAgentEngine.attachmentExtension("image/webp")).isEqualTo("webp");
        assertThat(AcpAgentEngine.attachmentExtension("image/gif")).isEqualTo("gif");
        assertThat(AcpAgentEngine.attachmentExtension("image/svg+xml")).isEqualTo("svgxml");
        assertThat(AcpAgentEngine.attachmentExtension("application/pdf")).isEqualTo("bin");
    }

    @Test
    @DisplayName("展示名剔除路径分隔与控制字符，保留中文，空名回退沙箱文件名")
    void attachmentDisplayName_sanitizes() {
        assertThat(AcpAgentEngine.attachmentDisplayName("../../etc/passwd", "fallback.png"))
                .isEqualTo("_.._etc_passwd");
        assertThat(AcpAgentEngine.attachmentDisplayName("截图 1.png", "fallback.png"))
                .isEqualTo("截图 1.png");
        assertThat(AcpAgentEngine.attachmentDisplayName(" ", "fallback.png")).isEqualTo("fallback.png");
        assertThat(AcpAgentEngine.attachmentDisplayName(null, "fallback.png")).isEqualTo("fallback.png");
    }
}
