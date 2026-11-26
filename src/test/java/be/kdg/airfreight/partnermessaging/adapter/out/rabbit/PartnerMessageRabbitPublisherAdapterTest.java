package be.kdg.airfreight.partnermessaging.adapter.out.rabbit;

import be.kdg.airfreight.common.events.PartnerMessageCreatedEvent;
import be.kdg.airfreight.common.messages.MessageKind;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import java.time.Duration;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PartnerMessageRabbitPublisherAdapterTest {
    @Test
    void sendsTheSavedFlmAsJsonWithItsMessageIdentity() {
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        RabbitTemplate telegrams = mock(RabbitTemplate.class);
        doAnswer(invocation -> {
            CorrelationData confirmation = invocation.getArgument(3);
            confirmation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        UUID id = UUID.randomUUID();
        LocalDateTime producedAt = LocalDateTime.of(2026, 10, 11, 10, 0);
        int formatVersion = 1;
        String body = "{\"messageId\":\"" + id + "\",\"data\":{\"flightNumber\":\"HJ221\"}}";
        PartnerMessageCreatedEvent event = new PartnerMessageCreatedEvent(
                id, producedAt, formatVersion, MessageKind.FLM, body);
        JsonMapper mapper = JsonMapper.builder().build();
        String serialized = mapper.writeValueAsString(event);
        assertFalse(mapper.readTree(serialized).has("message"));
        PartnerMessageCreatedEvent restored = mapper.readValue(serialized, PartnerMessageCreatedEvent.class);
        assertEquals(event, restored);

        new PartnerMessageRabbitPublisherAdapter(rabbit, telegrams, Duration.ofMillis(20)).publish(restored);

        ArgumentCaptor<Message> sent = ArgumentCaptor.forClass(Message.class);
        verify(rabbit).send(eq("partner-exchange"), eq("flm"), sent.capture(), any(CorrelationData.class));
        assertArrayEquals(body.getBytes(StandardCharsets.UTF_8), sent.getValue().getBody());
        assertEquals("application/json", sent.getValue().getMessageProperties().getContentType());
        assertEquals(id.toString(), sent.getValue().getMessageProperties().getMessageId());
        assertEquals(producedAt.toString(), sent.getValue().getMessageProperties().getHeaders().get("producedAt"));
        assertEquals(formatVersion, sent.getValue().getMessageProperties().getHeaders().get("formatVersion"));
        assertEquals(MessageDeliveryMode.PERSISTENT, sent.getValue().getMessageProperties().getDeliveryMode());
    }
    @Test
    void rejectedUnroutableAndUnconfirmedMessagesRemainFailures() {
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        var publisher = new PartnerMessageRabbitPublisherAdapter(rabbit, mock(RabbitTemplate.class), Duration.ofMillis(20));
        var event = new PartnerMessageCreatedEvent(UUID.randomUUID(), LocalDateTime.now(), 1, MessageKind.FLM, "{}");
        doAnswer(invocation -> {
            CorrelationData confirmation = invocation.getArgument(3);
            confirmation.getFuture().complete(new CorrelationData.Confirm(false, "broker rejected"));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        assertThrows(AmqpException.class, () -> publisher.publish(event));

        doAnswer(invocation -> {
            CorrelationData confirmation = invocation.getArgument(3);
            confirmation.setReturned(new ReturnedMessage(invocation.getArgument(2), 312, "NO_ROUTE", "partner-exchange", "flm"));
            confirmation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        assertThrows(AmqpException.class, () -> publisher.publish(event));

        doNothing().when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        assertThrows(AmqpException.class, () -> publisher.publish(event));
    }

    @Test
    void retryAfterConnectionFailureReusesMessageIdentityAndSavedBody() {
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        var publisher = new PartnerMessageRabbitPublisherAdapter(rabbit, mock(RabbitTemplate.class), Duration.ofMillis(20));
        var event = new PartnerMessageCreatedEvent(UUID.randomUUID(), LocalDateTime.now(), 1, MessageKind.FLM, "{\"saved\":true}");
        doThrow(new AmqpException("connection unavailable")).doAnswer(invocation -> {
            CorrelationData confirmation = invocation.getArgument(3);
            confirmation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        assertThrows(AmqpException.class, () -> publisher.publish(event));
        publisher.publish(event);
        ArgumentCaptor<Message> attempts = ArgumentCaptor.forClass(Message.class);
        verify(rabbit, times(2)).send(anyString(), anyString(), attempts.capture(), any(CorrelationData.class));
        for (Message attempt : attempts.getAllValues()) {
            assertEquals(event.eventUUID().toString(), attempt.getMessageProperties().getMessageId());
            assertEquals(event.body(), new String(attempt.getBody(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void telegramPublicationAlsoWaitsForBrokerAcceptanceAndKeepsMetadata() {
        RabbitTemplate telegrams = mock(RabbitTemplate.class);
        var publisher = new PartnerMessageRabbitPublisherAdapter(mock(RabbitTemplate.class), telegrams, Duration.ofMillis(20));
        var event = new PartnerMessageCreatedEvent(UUID.randomUUID(), LocalDateTime.now(), 1, MessageKind.MVT_ED, "MVT\nHJ221/01.BRU\nED1025");
        AtomicReference<Message> sent = new AtomicReference<>();
        doAnswer(invocation -> {
            MessagePostProcessor metadata = invocation.getArgument(3);
            MessageProperties properties = new MessageProperties();
            properties.setContentType(MessageProperties.CONTENT_TYPE_TEXT_PLAIN);
            sent.set(metadata.postProcessMessage(new Message(event.body().getBytes(StandardCharsets.UTF_8), properties)));
            CorrelationData confirmation = invocation.getArgument(4);
            confirmation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(telegrams).convertAndSend(eq("partner-exchange"), eq("mvt.ed"), eq(event.body()),
                any(MessagePostProcessor.class), any(CorrelationData.class));
        publisher.publish(event);
        assertEquals(event.eventUUID().toString(), sent.get().getMessageProperties().getMessageId());
        assertEquals(MessageProperties.CONTENT_TYPE_TEXT_PLAIN, sent.get().getMessageProperties().getContentType());
        assertArrayEquals(event.body().getBytes(StandardCharsets.UTF_8), sent.get().getBody());
    }

}
