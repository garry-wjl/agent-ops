package ink.garry.rd.agent.ws.infra.session.gateway;

import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.common.constant.RedisKeyConstant;
import lombok.RequiredArgsConstructor;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * 消息业务编号生成器：Redis 服务端秒级时间桶 + 原子自增序列。
 * <p>
 * 格式 {@code MSG + yyyyMMddHHmmss + 6 位定长序号}（Asia/Shanghai），例如
 * {@code MSG20261226001234000042}。时间来自 Redis {@code TIME}，序列由同一 Lua 脚本
 * 原子 {@code INCR}，多实例共用同一份 Redis 时不会重复且按时间、序号单调递增。
 * <p>
 * 数据库 {@code uk_message_num} 仍是最终唯一性兜底；Redis 重启/淘汰丢计数器时由落库冲突重试兜底。
 */
@Component
@RequiredArgsConstructor
public class RedisMessageNumGenerator {

    static final String PREFIX = "MSG";
    static final int MAX_SEQ = 999_999;
    static final int SEQ_KEY_TTL_SECONDS = 120;
    static final String SEQ_LUA_SCRIPT = """
            local t = redis.call('TIME')
            local sec = t[1]
            local key = KEYS[1] .. sec
            local seq = redis.call('INCR', key)
            if seq == 1 then
                redis.call('EXPIRE', key, ARGV[1])
            end
            return sec .. ':' .. seq
            """;

    private static final int CODE_SYSTEM_BUSY = 9001;
    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneId.of("Asia/Shanghai"));
    private static final String ERROR_MESSAGE = "消息编号生成失败，请稍后重试";

    private final RedissonClient redissonClient;

    /**
     * 生成下一条全局唯一、带时间顺序的消息业务编号。
     *
     * @return 消息业务编号；Redis 异常或单秒序号溢出时抛 {@link BusinessException}
     */
    public String nextMessageNum() {
        String raw;
        try {
            RScript script = redissonClient.getScript(StringCodec.INSTANCE);
            raw = script.eval(RScript.Mode.READ_WRITE, SEQ_LUA_SCRIPT, RScript.ReturnType.VALUE,
                    List.of(RedisKeyConstant.MESSAGE_NUM_SEQ_PREFIX),
                    String.valueOf(SEQ_KEY_TTL_SECONDS));
        } catch (RuntimeException e) {
            throw new BusinessException(CODE_SYSTEM_BUSY, ERROR_MESSAGE, e);
        }
        return parseAndFormat(raw);
    }

    private String parseAndFormat(String raw) {
        String[] parts = raw == null ? new String[0] : raw.split(":", 2);
        if (parts.length != 2) {
            throw new BusinessException(CODE_SYSTEM_BUSY, ERROR_MESSAGE + "：Redis 返回格式异常");
        }
        long epochSecond;
        long seq;
        try {
            epochSecond = Long.parseLong(parts[0]);
            seq = Long.parseLong(parts[1]);
        } catch (NumberFormatException e) {
            throw new BusinessException(CODE_SYSTEM_BUSY, ERROR_MESSAGE + "：Redis 返回格式异常");
        }
        if (epochSecond <= 0 || seq <= 0) {
            throw new BusinessException(CODE_SYSTEM_BUSY, ERROR_MESSAGE + "：Redis 返回数据非法");
        }
        if (seq > MAX_SEQ) {
            throw new BusinessException(CODE_SYSTEM_BUSY, ERROR_MESSAGE + "：单秒序列超出 6 位上限");
        }
        return PREFIX + TIME_FORMATTER.format(Instant.ofEpochSecond(epochSecond))
                + String.format(Locale.ROOT, "%06d", seq);
    }
}
