package ink.garry.rd.agent.ws.infra.session.repository;

import ink.garry.rd.agent.ws.domain.session.Message;
import ink.garry.rd.agent.ws.domain.session.valueobject.MessageRole;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.session.entity.MessageEntity;
import ink.garry.rd.agent.ws.infra.session.mapper.MessageMapper;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 消息仓储：唯一键冲突需转业务冲突异常供领域层换号重试。
 */
class MessageRepositoryImplTest {

    @Test
    void save_wrapsDuplicateKeyAsBusinessConflict() {
        MessageMapper mapper = mock(MessageMapper.class);
        when(mapper.insert(any(MessageEntity.class))).thenThrow(new DuplicateKeyException("dup"));
        MessageRepositoryImpl repository = new MessageRepositoryImpl(mapper);
        Message message = newMessage();

        assertThatThrownBy(() -> repository.save(message))
                .isInstanceOf(BusinessException.class)
                .hasMessage("消息编号冲突")
                .hasCauseInstanceOf(DuplicateKeyException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(1005);
        assertThat(message.getId()).isNull();
    }

    @Test
    void save_insertsNewMessageAndBackfillsId() {
        MessageMapper mapper = mock(MessageMapper.class);
        doAnswer(invocation -> {
            MessageEntity row = invocation.getArgument(0);
            row.setId(99L);
            return 1;
        }).when(mapper).insert(any(MessageEntity.class));
        MessageRepositoryImpl repository = new MessageRepositoryImpl(mapper);
        Message message = newMessage();

        repository.save(message);

        assertThat(message.getId()).isEqualTo(99L);
        verify(mapper, never()).updateById(any(MessageEntity.class));
    }

    private static Message newMessage() {
        Message message = new Message();
        message.setNum("MSG20261226001234000042");
        message.setSessionNum("SES-1");
        message.setRole(MessageRole.USER);
        message.setContent("hi");
        return message;
    }
}
