package ink.garry.rd.agent.ws.application.agentrunner.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ink.garry.rd.agent.ws.domain.sandbox.gateway.SandboxContainerGateway;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxCommandResult;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxExecBridge;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredentialResolver;
import jakarta.annotation.Resource;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RDeque;
import org.redisson.api.RedissonClient;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * OpenCode 池级 provider 预热：按模型维度预领取沙箱并完成 dummy {@code /prompt}，
 * 会话创建时优先取已热实例，避免首问吃掉 4s+ 冷启动。
 * <p>
 * 不改变 thinking / 表单 / Skill / 工具等功能语义；温池未命中时回退现有冷路径。
 */
@Slf4j
@Component
public class OpenCodePoolWarmupService {

    /** 温池队列：{@code opencode:warm-pool:{modelKey} → instanceId}。 */
    static final String POOL_QUEUE_KEY = "opencode:warm-pool:";
    /** 实例已按模型完成 provider 预热：{@code opencode:pool-warmed:{instanceId}:{modelKey}}。 */
    static final String INSTANCE_WARMED_KEY = "opencode:pool-warmed:";
    private static final String POOL_SESSION = "pool-warmup";

    @Resource
    private SandboxProperties sandboxProperties;
    @Resource
    private SandboxContainerGateway sandboxContainerGateway;
    @Resource
    private OpenSandboxExecBridge execBridge;
    @Resource
    private RedissonClient redissonClient;
    @Resource
    private ModelCredentialResolver modelCredentialResolver;
    @Resource
    private ObjectMapper objectMapper;

    private final AtomicBoolean replenishing = new AtomicBoolean(false);

    /**
     * 模型维度键：provider modelId + baseUrl，同一 endpoint 下同模型共享温状态。
     */
    public static String modelKey(ModelCredential credential) {
        if (credential == null) {
            return "";
        }
        String modelId = credential.modelId() == null ? "" : credential.modelId().trim();
        String baseUrl = credential.baseUrl() == null ? "" : credential.baseUrl().trim();
        return modelId + "|" + baseUrl;
    }

    /**
     * 从温池取出一个已预热实例；空或探活失败返回 null。
     */
    public String tryAcquire(ModelCredential credential) {
        if (!enabled() || credential == null) {
            return null;
        }
        String key = modelKey(credential);
        if (key.isBlank() || key.equals("|")) {
            return null;
        }
        RDeque<String> queue = redissonClient.getDeque(POOL_QUEUE_KEY + key);
        for (int i = 0; i < 3; i++) {
            String instanceId = queue.pollFirst();
            if (instanceId == null || instanceId.isBlank()) {
                return null;
            }
            if (sandboxContainerGateway.isAlive(instanceId) && isInstanceWarmed(instanceId, credential)) {
                log.info("[opencode][pool-warm] acquire hit modelKey={} instanceId={} left={}",
                        key, instanceId, queue.size());
                return instanceId;
            }
            clearInstanceWarmed(instanceId, credential);
            log.info("[opencode][pool-warm] acquire drop stale modelKey={} instanceId={}", key, instanceId);
        }
        return null;
    }

    public boolean isInstanceWarmed(String instanceId, ModelCredential credential) {
        if (instanceId == null || instanceId.isBlank() || credential == null) {
            return false;
        }
        String key = modelKey(credential);
        if (key.isBlank() || key.equals("|")) {
            return false;
        }
        RBucket<String> bucket = redissonClient.getBucket(INSTANCE_WARMED_KEY + instanceId + ":" + key);
        String marker = bucket.get();
        return marker != null && !marker.isBlank();
    }

    public void markInstanceWarmed(String instanceId, ModelCredential credential) {
        if (instanceId == null || instanceId.isBlank() || credential == null) {
            return;
        }
        String key = modelKey(credential);
        if (key.isBlank() || key.equals("|")) {
            return;
        }
        RBucket<String> bucket = redissonClient.getBucket(INSTANCE_WARMED_KEY + instanceId + ":" + key);
        bucket.set("1", Duration.ofMinutes(Math.max(1L, sandboxProperties.getTtlMinutes())));
    }

    private void clearInstanceWarmed(String instanceId, ModelCredential credential) {
        String key = modelKey(credential);
        RBucket<String> bucket = redissonClient.getBucket(INSTANCE_WARMED_KEY + instanceId + ":" + key);
        bucket.delete();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!enabled()) {
            return;
        }
        Thread.ofVirtual().name("opencode-pool-warm-boot").start(this::replenishSafe);
    }

    @Scheduled(fixedDelayString = "${sandbox.opencode-pool-warmup-interval-ms:20000}")
    public void scheduledReplenish() {
        replenishSafe();
    }

    private void replenishSafe() {
        if (!enabled()) {
            return;
        }
        if (!replenishing.compareAndSet(false, true)) {
            return;
        }
        try {
            List<String> modelNums = sandboxProperties.getOpencodePoolWarmupModelNums();
            if (modelNums == null || modelNums.isEmpty()) {
                return;
            }
            int size = Math.max(1, sandboxProperties.getOpencodePoolWarmupSizePerModel());
            for (String modelNum : modelNums) {
                if (modelNum == null || modelNum.isBlank()) {
                    continue;
                }
                try {
                    ensureStock(modelNum.trim(), size);
                } catch (Exception ex) {
                    log.warn("[opencode][pool-warm] replenish modelNum={} failed: {}",
                            modelNum, ex.getMessage());
                }
            }
        } finally {
            replenishing.set(false);
        }
    }

    private void ensureStock(String modelNum, int size) throws Exception {
        ModelCredential credential = modelCredentialResolver.resolve(modelNum);
        String key = modelKey(credential);
        RDeque<String> queue = redissonClient.getDeque(POOL_QUEUE_KEY + key);
        pruneDead(queue, credential);
        while (queue.size() < size) {
            String instanceId = createAndWarm(credential);
            if (instanceId == null) {
                break;
            }
            queue.addLast(instanceId);
            log.info("[opencode][pool-warm] stocked modelKey={} instanceId={} size={}",
                    key, instanceId, queue.size());
        }
        // 温池待命实例滑动续期，避免 TTL 空闲回收
        for (String instanceId : queue) {
            try {
                sandboxContainerGateway.renew(instanceId, (int) sandboxProperties.getTtlMinutes());
            } catch (Exception ex) {
                log.debug("[opencode][pool-warm] renew skip instanceId={}: {}", instanceId, ex.getMessage());
            }
        }
    }

    private void pruneDead(RDeque<String> queue, ModelCredential credential) {
        int n = queue.size();
        for (int i = 0; i < n; i++) {
            String instanceId = queue.pollFirst();
            if (instanceId == null) {
                break;
            }
            if (sandboxContainerGateway.isAlive(instanceId) && isInstanceWarmed(instanceId, credential)) {
                queue.addLast(instanceId);
            } else {
                clearInstanceWarmed(instanceId, credential);
                log.info("[opencode][pool-warm] prune dead instanceId={}", instanceId);
            }
        }
    }

    private String createAndWarm(ModelCredential credential) throws Exception {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("OPENCODE_THINKING", "off");
        // 温池保持模板默认规格，不触发 E2B 原地规格调整；按会话规格在领取时下发。
        String instanceId = sandboxContainerGateway.createWithTemplate(
                null, 0, (int) sandboxProperties.getTtlMinutes(),
                null, env, sandboxProperties.getOpencodeTemplate());
        String root = sandboxProperties.resolveWorkspaceRoot();
        try {
            Map<String, String> files = buildWarmFiles(credential);
            String bundleJson = objectMapper.writeValueAsString(files);
            execBridge.writeTextFile(instanceId, POOL_SESSION, env, sandboxProperties.getTtlMinutes(),
                    root + "/" + OpenCodeAgentEngine.BUNDLE_FILE, bundleJson);
            OpenSandboxCommandResult unpacked = execBridge.exec(instanceId, POOL_SESSION, env,
                    sandboxProperties.getTtlMinutes(),
                    OpenCodeAgentEngine.unpackBundleCommand(root, true));
            if (unpacked.exitCode() == null || unpacked.exitCode() != 0) {
                throw new IllegalStateException("unpack/serve failed: "
                        + (unpacked.stderr() == null ? "" : unpacked.stderr()));
            }
            String warmCmd = "cd " + shellQuote(root)
                    + " && OC_MODEL_ID=" + shellQuote(credential.modelId())
                    + " PYTHONUNBUFFERED=1 python3 -u .agentops-warmup.py";
            OpenSandboxCommandResult warmed = execBridge.exec(instanceId, POOL_SESSION, env,
                    sandboxProperties.getTtlMinutes(), warmCmd);
            if (warmed.exitCode() == null || warmed.exitCode() != 0) {
                throw new IllegalStateException("provider warmup failed: "
                        + (warmed.stderr() == null ? "" : warmed.stderr()));
            }
            markInstanceWarmed(instanceId, credential);
            return instanceId;
        } catch (Exception ex) {
            try {
                sandboxContainerGateway.kill(instanceId);
            } catch (Exception killEx) {
                log.debug("[opencode][pool-warm] kill failed instanceId={}: {}",
                        instanceId, killEx.getMessage());
            }
            throw ex;
        }
    }

    private Map<String, String> buildWarmFiles(ModelCredential credential) throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(OpenCodeAgentEngine.MODEL_KEY_FILE,
                credential.apiKey() == null ? "" : credential.apiKey());
        files.put(OpenCodeAgentEngine.SERVER_PASSWORD_FILE, serverPassword());
        files.put(".agentops-serve.sh", OpenCodeAgentEngine.serveScript());
        files.put(".agentops-warmup.py", OpenCodeAgentEngine.warmupScript());
        files.put("opencode.json", minimalOpenCodeConfig(credential));
        return files;
    }

    private String minimalOpenCodeConfig(ModelCredential credential) throws Exception {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("model", OpenCodeAgentEngine.modelRef(credential.modelId()));
        ObjectNode providers = objectMapper.createObjectNode();
        ObjectNode provider = objectMapper.createObjectNode();
        provider.put("name", "AgentOps");
        provider.putArray("env").add("AGENTOPS_MODEL_API_KEY");
        provider.put("package", "@opencode/ai/providers/openai-compatible");
        ObjectNode settings = objectMapper.createObjectNode();
        settings.put("baseURL", OpenCodeAgentEngine.openAiCompatibleBase(credential.baseUrl()));
        settings.put("apiKey", "{file:" + OpenCodeAgentEngine.MODEL_KEY_FILE + "}");
        provider.set("settings", settings);
        ObjectNode models = objectMapper.createObjectNode();
        ObjectNode model = objectMapper.createObjectNode();
        model.put("name", credential.modelId());
        model.put("modelID", credential.modelId());
        models.set(credential.modelId(), model);
        provider.set("models", models);
        providers.set(OpenCodeAgentEngine.PROVIDER_ID, provider);
        root.set("providers", providers);
        root.set("mcp", objectMapper.createObjectNode());
        return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);
    }

    private boolean enabled() {
        return sandboxProperties.isOpencodePoolWarmupEnabled()
                && sandboxProperties.getOpencodePoolWarmupModelNums() != null
                && !sandboxProperties.getOpencodePoolWarmupModelNums().isEmpty();
    }

    private String serverPassword() {
        String configured = sandboxProperties.getOpencodeServerPassword();
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        return "agentops-opencode";
    }

    private static String shellQuote(String value) {
        if (value == null) {
            return "''";
        }
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }
}
