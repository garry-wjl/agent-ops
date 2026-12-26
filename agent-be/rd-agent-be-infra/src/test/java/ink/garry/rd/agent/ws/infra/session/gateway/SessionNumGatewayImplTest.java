package ink.garry.rd.agent.ws.infra.session.gateway;

import ink.garry.rd.agent.ws.infra.common.util.BizNumGenerator;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 会话域编号网关：会话、消息、调用链编号均复用统一业务编号生成器。
 */
class SessionNumGatewayImplTest {

    @Test
    void routesAllNumsToBizNumGenerator() {
        BizNumGenerator bizNumGenerator = mock(BizNumGenerator.class);
        when(bizNumGenerator.generate("SES")).thenReturn("SES-1");
        when(bizNumGenerator.generate("MSG")).thenReturn("MSG20261226001234000042");
        when(bizNumGenerator.generate("TRC")).thenReturn("TRC-1");

        SessionNumGatewayImpl gateway = new SessionNumGatewayImpl(bizNumGenerator);

        assertThat(gateway.generateSessionNum()).isEqualTo("SES-1");
        assertThat(gateway.generateMessageNum()).isEqualTo("MSG20261226001234000042");
        assertThat(gateway.generateInvocationTraceNum()).isEqualTo("TRC-1");

        verify(bizNumGenerator).generate("SES");
        verify(bizNumGenerator).generate("MSG");
        verify(bizNumGenerator).generate("TRC");
        verifyNoMoreInteractions(bizNumGenerator);
    }
}
