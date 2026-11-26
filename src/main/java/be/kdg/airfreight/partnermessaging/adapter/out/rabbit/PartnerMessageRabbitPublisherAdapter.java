package be.kdg.airfreight.partnermessaging.adapter.out.rabbit;

import be.kdg.airfreight.partnermessaging.adapter.config.PartnerRabbitTopology;
import be.kdg.airfreight.common.messages.MessageKind;
import be.kdg.airfreight.common.events.PartnerMessageCreatedEvent;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.AmqpException;
import org.springframework.beans.factory.annotation.Value;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;
import org.springframework.modulith.events.ApplicationModuleListener;
import java.nio.charset.StandardCharsets;

@Component
class PartnerMessageRabbitPublisherAdapter {
    private final RabbitTemplate rabbit;
    private final RabbitTemplate mvtRabbit;
    private final Duration confirmTimeout;

    PartnerMessageRabbitPublisherAdapter(RabbitTemplate rabbitTemplate, RabbitTemplate mvtRabbitTemplate,
            @Value("${airfreight.messaging.confirm-timeout:10s}") Duration confirmTimeout) {
        this.rabbit = rabbitTemplate;
        this.mvtRabbit = mvtRabbitTemplate;
        this.confirmTimeout = confirmTimeout;
    }

    @ApplicationModuleListener
    void publish(PartnerMessageCreatedEvent event) {
        CorrelationData confirmation = new CorrelationData();
        if (event.kind().isTelegram()) {
            mvtRabbit.convertAndSend(PartnerRabbitTopology.EXCHANGE, routingKey(event.kind()), event.body(),
                    wire -> withMetadata(wire, event), confirmation);
        } else {
            // Saved JSON is already serialized; the JSON converter would quote a String again.
            MessageProperties properties = new MessageProperties();
            properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            Message wire = new Message(event.body().getBytes(StandardCharsets.UTF_8), properties);
            rabbit.send(PartnerRabbitTopology.EXCHANGE, routingKey(event.kind()), withMetadata(wire, event), confirmation);
        }
        awaitBrokerAcceptance(confirmation);
    }

    // Throwing keeps the Modulith publication pending for the scheduled retry.
    private void awaitBrokerAcceptance(CorrelationData confirmation) {
        try {
            var result = confirmation.getFuture().get(confirmTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!result.ack()) throw new AmqpException("Partner broker rejected publication: " + result.reason());
            if (confirmation.getReturned() != null) {
                throw new AmqpException("Partner message could not be routed: " + confirmation.getReturned().getReplyText());
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AmqpException("Interrupted while awaiting partner broker confirmation", exception);
        } catch (ExecutionException | TimeoutException exception) {
            throw new AmqpException("Partner broker did not confirm publication", exception);
        }
    }

    private String routingKey(MessageKind kind) {
        return switch (kind) {
            case FLM -> PartnerRabbitTopology.FLM;
            case CPM -> PartnerRabbitTopology.CPM;
            case MVT_ED -> PartnerRabbitTopology.MVT_ED;
            case MVT_EA -> PartnerRabbitTopology.MVT_EA;
            case MVT_AD -> PartnerRabbitTopology.MVT_AD;
            case MVT_AA -> PartnerRabbitTopology.MVT_AA;
        };
    }

    private Message withMetadata(Message wire, PartnerMessageCreatedEvent event) {
        MessageProperties properties = wire.getMessageProperties();
        properties.setMessageId(event.eventUUID().toString());
        properties.setHeader("producedAt", event.eventPit().toString());
        properties.setHeader("formatVersion", event.formatVersion());
        properties.setContentEncoding("UTF-8");
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        return wire;
    }
}
