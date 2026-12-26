package ink.garry.rd.agent.ws.domain.session;

import ink.garry.rd.agent.ws.domain.agent.valueobject.InputType;
import ink.garry.rd.agent.ws.domain.common.DomainEventConstant;
import ink.garry.rd.agent.ws.domain.session.gateway.SessionNumGateway;
import ink.garry.rd.agent.ws.domain.session.repository.MessageRepository;
import ink.garry.rd.agent.ws.domain.session.repository.SessionRepository;
import ink.garry.rd.agent.ws.facade.domain.DomainEventDTO;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 消息落库唯一键冲突时，需重新发号重试，且事件只发布一次。
 */
class SessionMessageNumRetryTest {

    @Test
    void appendUserMessage_retriesOnConflictAndPublishesOnce() {
        List<String> attempts = new ArrayList<>();
        List<Message> saved = new ArrayList<>();
        List<DomainEventDTO> events = new ArrayList<>();
        AtomicInteger seq = new AtomicInteger();
        Session session = sessionWithFailingOnce(attempts, saved, events, seq);

        Message message = session.appendUserMessage("你好", InputType.TEXT, "TRC-1", "RUN-1", "alice");

        assertThat(message.getNum()).isEqualTo("MSG-2");
        assertThat(attempts).containsExactly("MSG-1", "MSG-2");
        assertThat(saved).hasSize(1);
        assertThat(saved.get(0).getNum()).isEqualTo("MSG-2");
        assertThat(events).hasSize(1);
        assertThat(events.get(0).getType()).isEqualTo(DomainEventConstant.MESSAGE_SAVED);
        assertThat(((Map<?, ?>) events.get(0).getData()).get("messageNum")).isEqualTo("MSG-2");
    }

    @Test
    void appendAssistantMessage_retriesOnConflict() {
        List<String> attempts = new ArrayList<>();
        List<Message> saved = new ArrayList<>();
        List<DomainEventDTO> events = new ArrayList<>();
        AtomicInteger seq = new AtomicInteger();
        Session session = sessionWithFailingOnce(attempts, saved, events, seq);

        Message message = session.appendAssistantMessage("好的", null, null, null,
                "TRC-1", "RUN-1", null, "alice");

        assertThat(message.getNum()).isEqualTo("MSG-2");
        assertThat(attempts).containsExactly("MSG-1", "MSG-2");
        assertThat(saved).hasSize(1);
        assertThat(events).hasSize(1);
    }

    @Test
    void appendUserMessage_givesUpAfterMaxAttempts() {
        List<String> attempts = new ArrayList<>();
        List<DomainEventDTO> events = new ArrayList<>();
        Session session = sessionWithAlwaysConflict(attempts, events);

        assertThatThrownBy(() -> session.appendUserMessage("你好", InputType.TEXT, "TRC-1", "alice"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("消息编号冲突")
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(1005);
        assertThat(attempts).containsExactly("MSG-1", "MSG-2", "MSG-3", "MSG-4", "MSG-5");
        assertThat(events).isEmpty();
    }

    @Test
    void appendUserMessage_doesNotRetryNonConflictFailure() {
        List<String> attempts = new ArrayList<>();
        List<DomainEventDTO> events = new ArrayList<>();
        Session session = sessionWithRepository((message) -> {
            attempts.add(message.getNum());
            throw new BusinessException(9001, "boom");
        }, events);

        assertThatThrownBy(() -> session.appendUserMessage("你好", InputType.TEXT, "TRC-1", "alice"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("boom");
        assertThat(attempts).containsExactly("MSG-1");
        assertThat(events).isEmpty();
    }

    @Test
    void appendUserMessage_doesNotRetryWhenMessageAlreadyPersisted() {
        List<String> attempts = new ArrayList<>();
        List<DomainEventDTO> events = new ArrayList<>();
        Session session = sessionWithRepository((message) -> {
            attempts.add(message.getNum());
            message.setId(77L);
            throw new BusinessException(1005, "消息编号冲突");
        }, events);

        assertThatThrownBy(() -> session.appendUserMessage("你好", InputType.TEXT, "TRC-1", "alice"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("消息编号冲突");
        assertThat(attempts).containsExactly("MSG-1");
        assertThat(events).isEmpty();
    }

    private static Session sessionWithFailingOnce(List<String> attempts, List<Message> saved,
                                                  List<DomainEventDTO> events, AtomicInteger seq) {
        AtomicInteger failures = new AtomicInteger(1);
        return sessionWithContext(new MessageRepository() {
            @Override
            public void save(Message entity) {
                attempts.add(entity.getNum());
                if (failures.getAndDecrement() > 0) {
                    throw new BusinessException(1005, "消息编号冲突");
                }
                saved.add(entity);
            }

            @Override
            public Message findByNum(String num) {
                return null;
            }

            @Override
            public void deleteByNum(String num) {
            }
        }, events, seq);
    }

    private static Session sessionWithAlwaysConflict(List<String> attempts, List<DomainEventDTO> events) {
        return sessionWithContext(new MessageRepository() {
            @Override
            public void save(Message entity) {
                attempts.add(entity.getNum());
                throw new BusinessException(1005, "消息编号冲突");
            }

            @Override
            public Message findByNum(String num) {
                return null;
            }

            @Override
            public void deleteByNum(String num) {
            }
        }, events, new AtomicInteger());
    }

    private static Session sessionWithRepository(java.util.function.Consumer<Message> onSave,
                                                 List<DomainEventDTO> events) {
        return sessionWithContext(new MessageRepository() {
            @Override
            public void save(Message entity) {
                onSave.accept(entity);
            }

            @Override
            public Message findByNum(String num) {
                return null;
            }

            @Override
            public void deleteByNum(String num) {
            }
        }, events, new AtomicInteger());
    }

    private static Session sessionWithContext(MessageRepository repository,
                                              List<DomainEventDTO> events, AtomicInteger seq) {
        Session session = new Session();
        session.setNum("SES-1");
        session.setCreatorUserId("alice");
        session.setTitle("已有标题");
        session.setSessionRepository(new SessionRepository() {
            @Override
            public void save(Session aggregate) {
            }

            @Override
            public Session findByNum(String num) {
                return null;
            }

            @Override
            public void deleteByNum(String num) {
            }
        });
        session.setSessionNumGateway(new SessionNumGateway() {
            @Override
            public String generateSessionNum() {
                return "SES-X";
            }

            @Override
            public String generateMessageNum() {
                return "MSG-" + seq.incrementAndGet();
            }

            @Override
            public String generateInvocationTraceNum() {
                return "TRC-X";
            }
        });
        session.setMessageRepository(repository);
        session.setDomainEventPublisher(events::add);
        return session;
    }
}
