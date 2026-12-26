package ink.garry.rd.agent.ws.infra.session.gateway;

import ink.garry.rd.agent.ws.infra.common.util.BizNumGenerator;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 会话域编号网关：仅消息编号走 Redis 秒级序列，其余仍用原生成器。
 */
class SessionNumGatewayImplTest {

    @Test
    void routesMessageNumToRedisGenerator() {
        BizNumGenerator bizNumGenerator = mock(BizNumGenerator.class);
        RedisMessageNumGenerator redisGenerator = mock(RedisMessageNumGenerator.class);
        when(bizNumGenerator.generate("SES")).thenReturn("SES-1");
        when(bizNumGenerator.generate("TRC")).thenReturn("TRC-1");
        when(redisGenerator.nextMessageNum()).thenReturn("MSG20261226001234000042");

        SessionNumGatewayImpl gateway = new SessionNumGatewayImpl(bizNumGenerator, redisGenerator);

        assertThat(gateway.generateSessionNum()).isEqualTo("SES-1");
        assertThat(gateway.generateMessageNum()).isEqualTo("MSG20261226001234000042");
        assertThat(gateway.generateInvocationTraceNum()).isEqualTo("TRC-1");

        verify(redisGenerator).nextMessageNum();
        verifyNoMoreInteractions(redisGenerator);
    }
}
