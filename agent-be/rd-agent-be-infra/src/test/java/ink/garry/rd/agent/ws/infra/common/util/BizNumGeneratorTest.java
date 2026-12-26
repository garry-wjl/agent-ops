package ink.garry.rd.agent.ws.infra.common.util;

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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 通用业务编号生成器：前缀、Redis 秒级序列、边界、异常兜底。
 */
class BizNumGeneratorTest {

    @Test
    void generate_formatsPrefixRedisTimeAndSixDigitSequence() {
        RedissonClient redisson = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(redisson.getScript(StringCodec.INSTANCE)).thenReturn(script);
        stubEval(script, "1798215154:42");

        BizNumGenerator generator = new BizNumGenerator(redisson, 1L);

        assertThat(generator.generate("MSG")).isEqualTo("MSG20261226001234000042");
        verify(script).eval(eq(RScript.Mode.READ_WRITE),
                eq(BizNumGenerator.SEQ_LUA_SCRIPT),
                eq(RScript.ReturnType.VALUE),
                eq(List.of("biz:seq:MSG:")),
                eq(String.valueOf(BizNumGenerator.SEQ_KEY_TTL_SECONDS)));
    }

    @Test
    void generate_usesIsolatedRedisKeyPerPrefix() {
        RedissonClient redisson = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(redisson.getScript(StringCodec.INSTANCE)).thenReturn(script);
        stubEval(script, "1798215154:1");

        BizNumGenerator generator = new BizNumGenerator(redisson, 1L);

        assertThat(generator.generate("AGT")).isEqualTo("AGT20261226001234000001");
        assertThat(generator.generate("SES")).isEqualTo("SES20261226001234000001");
        verify(script).eval(eq(RScript.Mode.READ_WRITE),
                eq(BizNumGenerator.SEQ_LUA_SCRIPT),
                eq(RScript.ReturnType.VALUE),
                eq(List.of("biz:seq:AGT:")),
                eq(String.valueOf(BizNumGenerator.SEQ_KEY_TTL_SECONDS)));
        verify(script).eval(eq(RScript.Mode.READ_WRITE),
                eq(BizNumGenerator.SEQ_LUA_SCRIPT),
                eq(RScript.ReturnType.VALUE),
                eq(List.of("biz:seq:SES:")),
                eq(String.valueOf(BizNumGenerator.SEQ_KEY_TTL_SECONDS)));
    }

    @Test
    void generate_acceptsBoundarySequences() {
        RedissonClient redisson = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(redisson.getScript(StringCodec.INSTANCE)).thenReturn(script);
        BizNumGenerator generator = new BizNumGenerator(redisson, 1L);

        stubEval(script, "1798214401:1");
        assertThat(generator.generate("AGT")).isEqualTo("AGT20261226000001000001");

        stubEval(script, "1798214401:999999");
        assertThat(generator.generate("AGT")).isEqualTo("AGT20261226000001999999");
    }

    @Test
    void generate_rejectsMalformedRedisResponse() {
        RedissonClient redisson = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(redisson.getScript(StringCodec.INSTANCE)).thenReturn(script);
        BizNumGenerator generator = new BizNumGenerator(redisson, 1L);

        for (String raw : new String[]{null, "", "bad", "123:abc", "0:1", "123:0", "-1:1"}) {
            stubEval(script, raw);
            assertThatThrownBy(() -> generator.generate("MSG"))
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getCode())
                    .isEqualTo(9001);
        }
    }

    @Test
    void generate_rejectsSequenceOverflow() {
        RedissonClient redisson = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(redisson.getScript(StringCodec.INSTANCE)).thenReturn(script);
        stubEval(script, "1798214401:1000000");

        BizNumGenerator generator = new BizNumGenerator(redisson, 1L);

        assertThatThrownBy(() -> generator.generate("MSG"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("超出 6 位上限")
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(9001);
    }

    @Test
    void generate_rejectsBlankPrefixWithoutRedisCall() {
        RedissonClient redisson = mock(RedissonClient.class);
        BizNumGenerator generator = new BizNumGenerator(redisson, 1L);

        assertThatThrownBy(() -> generator.generate(" "))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("业务前缀不能为空")
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(9001);
        verifyNoInteractions(redisson);
    }

    @Test
    void generate_wrapsRedisFailureAsBusinessException() {
        RedissonClient redisson = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(redisson.getScript(StringCodec.INSTANCE)).thenReturn(script);
        doThrow(new RuntimeException("redis down")).when(script)
                .eval(any(RScript.Mode.class), anyString(), any(RScript.ReturnType.class),
                        anyList(), any(Object[].class));

        BizNumGenerator generator = new BizNumGenerator(redisson, 1L);

        assertThatThrownBy(() -> generator.generate("AGT"))
                .isInstanceOf(BusinessException.class)
                .hasCauseInstanceOf(RuntimeException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(9001);
    }

    @Test
    void nextLongId_stillUsesSnowflakeWithoutRedis() {
        RedissonClient redisson = mock(RedissonClient.class);
        BizNumGenerator generator = new BizNumGenerator(redisson, 1L);

        long first = generator.nextLongId();
        long second = generator.nextLongId();

        assertThat(first).isPositive();
        assertThat(second).isGreaterThan(first);
        verifyNoInteractions(redisson);
    }

    private static void stubEval(RScript script, String raw) {
        doReturn(raw).when(script).eval(any(RScript.Mode.class), anyString(),
                any(RScript.ReturnType.class), anyList(), any(Object[].class));
    }
}
