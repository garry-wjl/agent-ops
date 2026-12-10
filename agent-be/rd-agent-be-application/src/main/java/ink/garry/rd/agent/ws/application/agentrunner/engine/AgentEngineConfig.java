package ink.garry.rd.agent.ws.application.agentrunner.engine;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 注册 {@link AgentEngineProperties}、{@link AcpRunProperties}。
 */
@Configuration
@EnableConfigurationProperties({AgentEngineProperties.class, AcpRunProperties.class})
public class AgentEngineConfig {
}
