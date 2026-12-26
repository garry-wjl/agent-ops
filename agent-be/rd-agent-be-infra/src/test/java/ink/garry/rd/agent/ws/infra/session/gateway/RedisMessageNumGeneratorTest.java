package ink.garry.rd.agent.ws.infra.session.gateway;

import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Redis 消息编号生成器：格式、边界、异常兜底。
 */
class RedisMessageNumGeneratorTest {

    @Test
    void nextMessageNum_formatsRedisTimeAndSixDigitSequence() {
        RedissonClient redisson = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(redisson.getScript(StringCodec.INSTANCE)).thenReturn(script);
        stubEval(script, "1798215154:42");

        RedisMessageNumGenerator generator = new RedisMessageNumGenerator(redisson);

        assertThat(generator.nextMessageNum()).isEqualTo("MSG20261226001234000042");
        verify(script).eval(eq(RScript.Mode.READ_WRITE),
                eq(RedisMessageNumGenerator.SEQ_LUA_SCRIPT),
                eq(RScript.ReturnType.VALUE),
                eq(List.of("msg:seq:")),
                eq(String.valueOf(RedisMessageNumGenerator.SEQ_KEY_TTL_SECONDS)));
    }

    @Test
    void nextMessageNum_acceptsBoundarySequences() {
        RedissonClient redisson = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(redisson.getScript(StringCodec.INSTANCE)).thenReturn(script);
        RedisMessageNumGenerator generator = new RedisMessageNumGenerator(redisson);

        stubEval(script, "1798214401:1");
        assertThat(generator.nextMessageNum()).isEqualTo("MSG20261226000001000001");

        stubEval(script, "1798214401:999999");
        assertThat(generator.nextMessageNum()).isEqualTo("MSG20261226000001999999");
    }

    @Test
    void nextMessageNum_rejectsMalformedRedisResponse() {
        RedissonClient redisson = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(redisson.getScript(StringCodec.INSTANCE)).thenReturn(script);
        RedisMessageNumGenerator generator = new RedisMessageNumGenerator(redisson);

        for (String raw : new String[]{null, "", "bad", "123:abc", "0:1", "123:0", "-1:1"}) {
            stubEval(script, raw);
            assertThatThrownBy(generator::nextMessageNum)
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getCode())
                    .isEqualTo(9001);
        }
    }

    @Test
    void nextMessageNum_rejectsSequenceOverflow() {
        RedissonClient redisson = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(redisson.getScript(StringCodec.INSTANCE)).thenReturn(script);
        stubEval(script, "1798214401:1000000");

        RedisMessageNumGenerator generator = new RedisMessageNumGenerator(redisson);

        assertThatThrownBy(generator::nextMessageNum)
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("超出 6 位上限")
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(9001);
    }

    @Test
    void nextMessageNum_wrapsRedisFailureAsBusinessException() {
        RedissonClient redisson = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(redisson.getScript(StringCodec.INSTANCE)).thenReturn(script);
        doThrow(new RuntimeException("redis down")).when(script)
                .eval(any(RScript.Mode.class), anyString(), any(RScript.ReturnType.class),
                        anyList(), any(Object[].class));

        RedisMessageNumGenerator generator = new RedisMessageNumGenerator(redisson);

        assertThatThrownBy(generator::nextMessageNum)
                .isInstanceOf(BusinessException.class)
                .hasCauseInstanceOf(RuntimeException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(9001);
    }

    private static void stubEval(RScript script, String raw) {
        doReturn(raw).when(script).eval(any(RScript.Mode.class), anyString(),
                any(RScript.ReturnType.class), anyList(), any(Object[].class));
    }
}
