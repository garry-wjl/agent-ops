package ink.garry.rd.agent.ws.client.agent.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Agent 列表项查询 DTO（对外列表查询用；与 {@code AgentVO} 字段一一对应）。
 * <p>
 * 由 AgentQueryService 组装；adapter 层经 assembler 转为 {@code AgentVO} 出参。
 */
@Data
public class AgentListItemDTO {

    /** Agent 业务编号 AGT... */
    private String num;
    /** Agent 显示名 */
    private String name;
    /** Agent 描述 */
    private String description;
    /** 状态 DRAFT_ONLY / PUBLISHED / OFFLINE / PENDING_SYNC */
    private String status;
    /** Skill 数量 */
    private Integer skillNum;
    /** Skill 名称列表 */
    private List<String> skillNames;
    /** 来源标识 MANUAL / NACOS（派生字段，不入库） */
    private String agentSource;
    /** 创建方式 CONFIG / A2A */
    private String creationMode;

    /** 执行引擎 DEFAULT / ACP */
    private String engine;

    /** ACP 引擎画像；仅 engine=ACP 时有意义，空值视为 OPENCODE */
    private String engineProfile;
    /** 该引擎画像的能力档位，前端据此禁用开关 */
    private Map<String, String> capabilities;
    /** 创建时间 */
    private LocalDateTime createTime;
    /** 最后更新时间 */
    private LocalDateTime updateTime;
}
