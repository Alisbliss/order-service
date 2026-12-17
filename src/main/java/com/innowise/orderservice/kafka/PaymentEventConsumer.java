package com.innowise.orderservice.kafka;

import com.innowise.orderservice.kafka.event.PaymentCompletedEvent;
import com.innowise.orderservice.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentEventConsumer {

    private final OrderService orderService;

    @KafkaListener(
            topics = "${spring.kafka.topic.payment-events}",
            groupId = "${spring.kafka.consumer.group-id}")
    public void onPaymentCompleted(PaymentCompletedEvent event) {
        if (event == null || event.getOrderId() == null) {
            log.warn("Received empty PAYMENT_COMPLETED event, skipping");
            return;
        }
        orderService.applyPaymentResult(event.getOrderId(), event.getStatus());
    }
}