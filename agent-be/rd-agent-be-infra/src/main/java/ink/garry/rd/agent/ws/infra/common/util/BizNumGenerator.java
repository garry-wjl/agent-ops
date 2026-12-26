package ink.garry.rd.agent.ws.infra.common.util;

import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.common.constant.RedisKeyConstant;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * 业务编号生成器：Redis 服务端秒级时间桶 + 按业务前缀隔离的原子自增序列。
 * <p>
 * 格式 {@code {TYPE} + yyyyMMddHHmmss + 6 位定长序号}（Asia/Shanghai），例如
 * {@code AGT20261226001234000042}。时间来自 Redis {@code TIME}，序列由同一 Lua 脚本
 * 原子 {@code INCR}，多实例共用同一份 Redis 时不会重复且按时间、序号单调递增。
 * <p>
 * 数据库唯一索引仍是最终兜底；消息落库冲突时由会话聚合重新发号重试。
 */
@Component
public class BizNumGenerator {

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
    private static final String ERROR_MESSAGE = "业务编号生成失败，请稍后重试";

    private final RedissonClient redissonClient;
    private final Snowflake snowflake;

    public BizNumGenerator(RedissonClient redissonClient,
                           @Value("${app.snowflake.worker-id:1}") long workerId) {
        this.redissonClient = redissonClient;
        this.snowflake = new Snowflake(workerId);
    }

    /**
     * 生成下一条带业务前缀的唯一有序业务编号。
     *
     * @param typePrefix 业务类型前缀，例如 AGT / SES / MSG / SKL
     * @return 业务编号；Redis 异常或单秒序号溢出时抛 {@link BusinessException}
     */
    public String generate(String typePrefix) {
        if (typePrefix == null || typePrefix.isBlank()) {
            throw new BusinessException(CODE_SYSTEM_BUSY, ERROR_MESSAGE + "：业务前缀不能为空");
        }
        String raw;
        try {
            String sequenceBaseKey = RedisKeyConstant.BIZ_NUM_SEQ_PREFIX + typePrefix + ":";
            RScript script = redissonClient.getScript(StringCodec.INSTANCE);
            raw = script.eval(RScript.Mode.READ_WRITE, SEQ_LUA_SCRIPT, RScript.ReturnType.VALUE,
                    List.of(sequenceBaseKey),
                    String.valueOf(SEQ_KEY_TTL_SECONDS));
        } catch (RuntimeException e) {
            throw new BusinessException(CODE_SYSTEM_BUSY, ERROR_MESSAGE, e);
        }
        return parseAndFormat(typePrefix, raw);
    }

    public long nextLongId() {
        return snowflake.nextId();
    }

    private String parseAndFormat(String typePrefix, String raw) {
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
        return typePrefix + TIME_FORMATTER.format(Instant.ofEpochSecond(epochSecond))
                + String.format(Locale.ROOT, "%06d", seq);
    }
}
