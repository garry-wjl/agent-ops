package ink.garry.rd.agent.ws.application.agent;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import ink.garry.rd.agent.ws.application.agent.AgentQueryService;
import ink.garry.rd.agent.ws.client.agent.dto.AgentVersionViewDTO;
import ink.garry.rd.agent.ws.infra.agent.entity.AgentEntity;
import ink.garry.rd.agent.ws.infra.agent.entity.AgentVersionEntity;
import ink.garry.rd.agent.ws.infra.agent.mapper.AgentMapper;
import ink.garry.rd.agent.ws.infra.agent.mapper.AgentVersionMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link AgentQueryService#versionList} 排序回归测试。
 * <p>
 * 回归场景：DRAFT 行的 {@code published_at} 为 NULL，旧实现按 publishedAt 倒序会把草稿排到最后，
 * 版本数超过 limit 时最新创建的草稿被 LIMIT 截断，前端版本列表看不到它。
 * 现改为按 {@code create_time DESC, id DESC} 排序，保证最新创建的版本（含草稿）始终在结果集内。
 */
@ExtendWith(MockitoExtension.class)
class AgentQueryServiceVersionListTest {

    @Mock
    private AgentMapper agentMapper;
    @Mock
    private AgentVersionMapper agentVersionMapper;

    @InjectMocks
    private AgentQueryService service;

    /** LambdaQueryWrapper 需要先注册实体的 TableInfo 缓存，否则单测环境无 MyBatis 上下文会报错。 */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, AgentEntity.class);
        TableInfoHelper.initTableInfo(assistant, AgentVersionEntity.class);
    }

    @Test
    void versionList_shouldOrderByCreateTimeDescInsteadOfPublishedAt() {
        AgentEntity agent = new AgentEntity();
        agent.setNum("AG-1");
        agent.setCreationMode("CONFIG");
        when(agentMapper.selectOne(any())).thenReturn(agent);

        LocalDateTime newest = LocalDateTime.of(2026, 12, 4, 10, 0);
        AgentVersionEntity draft = version("AVN-draft", "DRAFT", null, newest);
        AgentVersionEntity published = version("AVN-pub", "PUBLISHED", newest.minusDays(3),
                newest.minusDays(3));
        when(agentVersionMapper.selectList(any())).thenReturn(List.of(draft, published));

        List<AgentVersionViewDTO> result = service.versionList("AG-1", 50);

        assertEquals(2, result.size());
        // createTime 必须透出，前端才能展示 / 排序
        assertEquals(newest, result.get(0).getCreateTime());

        ArgumentCaptor<Wrapper> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(agentVersionMapper).selectList(captor.capture());
        String sql = captor.getValue().getSqlSegment();
        assertTrue(sql.contains("create_time DESC"), "应按创建时间倒序: " + sql);
        assertTrue(sql.contains("id DESC"), "create_time 相同时按 id 倒序: " + sql);
        assertFalse(sql.contains("published_at"), "不应再按 published_at 排序: " + sql);
    }

    private AgentVersionEntity version(String num, String status, LocalDateTime publishedAt,
                                       LocalDateTime createTime) {
        AgentVersionEntity v = new AgentVersionEntity();
        v.setNum(num);
        v.setAgentNum("AG-1");
        v.setStatus(status);
        v.setPublishedAt(publishedAt);
        v.setCreateTime(createTime);
        return v;
    }
}
