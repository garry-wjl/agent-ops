package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ink.garry.rd.agent.ws.application.agentrunner.AgentInvokeFrame;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AgentEngine;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 通道选择：只按声明表与能力档位判定，不认引擎名。
 */
class EngineRunChannelResolverTest {

    @Test
    void disabledFallsBackToNativeHttp() {
        AcpRunProperties properties = new AcpRunProperties();
        properties.setEnabled(false);
        EngineRunChannelResolver resolver = new EngineRunChannelResolver(properties);

        assertEquals(EngineRunChannel.NATIVE_HTTP,
                resolver.resolve(AgentEngine.ACP, AcpEngineProfile.OPENCODE, Set.of()));
    }

    @Test
    void enabledUsesDefaultTransport() {
        AcpRunProperties properties = new AcpRunProperties();
        properties.setEnabled(true);
        properties.setDefaultTransport(EngineRunChannel.ACP);
        EngineRunChannelResolver resolver = new EngineRunChannelResolver(properties);

        assertEquals(EngineRunChannel.ACP,
                resolver.resolve(AgentEngine.ACP, AcpEngineProfile.OPENCODE, Set.of()));
    }

    @Test
    void declaredNativeTransportWinsWhenCapabilityActive() {
        AcpRunProperties properties = new AcpRunProperties();
        properties.setEnabled(true);
        properties.setDefaultTransport(EngineRunChannel.ACP);
        AcpRunProperties.Profile profile = new AcpRunProperties.Profile();
        profile.setTransports(Map.of(EngineRunChannelResolver.CAP_STRUCTURED_OUTPUT,
                EngineRunChannel.NATIVE_HTTP));
        properties.setProfiles(Map.of("opencode", profile));
        EngineRunChannelResolver resolver = new EngineRunChannelResolver(properties);

        assertEquals(EngineRunChannel.NATIVE_HTTP, resolver.resolve(
                AgentEngine.ACP, AcpEngineProfile.OPENCODE,
                Set.of(EngineRunChannelResolver.CAP_STRUCTURED_OUTPUT)));
        assertEquals(EngineRunChannel.ACP, resolver.resolve(
                AgentEngine.ACP, AcpEngineProfile.OPENCODE, Set.of()));
    }

    @Test
    void defaultEngineNeverUsesAcpChannel() {
        AcpRunProperties properties = new AcpRunProperties();
        properties.setEnabled(true);
        properties.setDefaultTransport(EngineRunChannel.ACP);
        EngineRunChannelResolver resolver = new EngineRunChannelResolver(properties);

        assertEquals(EngineRunChannel.NATIVE_HTTP,
                resolver.resolve(AgentEngine.DEFAULT, null, Set.of()));
    }

    @Test
    void activeCapabilitiesOnlyContainsStructuredOutputWhenEnabled() {
        assertTrue(EngineRunChannelResolver.activeCapabilities(true)
                .contains(EngineRunChannelResolver.CAP_STRUCTURED_OUTPUT));
        assertTrue(EngineRunChannelResolver.activeCapabilities(false).isEmpty());
    }

    @Test
    void textChunkProducesIncrementalFrame() {
        AcpFrameTranslator translator = new AcpFrameTranslator("demo");
        List<AgentInvokeFrame> frames = translator.onLine("FRAME\tM\t{\"text\":\"he\"}");
        assertEquals(1, frames.size());
        AgentInvokeFrame frame = frames.get(0);
        assertFalse(frame.getAgentEvent().isLast());
        assertEquals("true", String.valueOf(
                frame.getAgentEvent().getMessage().getMetadata().get(AcpFrameTranslator.META_INCREMENTAL)));
    }

    @Test
    void unknownLineIsIgnored() {
        AcpFrameTranslator translator = new AcpFrameTranslator("demo");
        assertTrue(translator.onLine("garbage").isEmpty());
        assertTrue(translator.onLine("").isEmpty());
    }
}
