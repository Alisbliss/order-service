package com.innowise.orderservice.kafka;

import com.innowise.orderservice.entity.Order;
import com.innowise.orderservice.entity.OrderStatus;
import com.innowise.orderservice.kafka.event.PaymentStatusEvent;
import com.innowise.orderservice.repository.OrderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentEventConsumer {

    private final OrderRepository orderRepository;

    @KafkaListener(
            topics = "${spring.kafka.topic.create-payment:create-payment}",
            groupId = "${spring.kafka.consumer.group-id:order-service}")
    @Transactional
    public void onPaymentCreated(PaymentStatusEvent event) {
        if (event == null || event.getOrderId() == null) {
            log.warn("Received empty CREATE_PAYMENT event, skipping");
            return;
        }
        OrderStatus targetStatus = mapStatus(event.getStatus());
        if (targetStatus == null) {
            log.warn("Unsupported payment status '{}' for order {}", event.getStatus(), event.getOrderId());
            return;
        }
        orderRepository.findById(event.getOrderId()).ifPresentOrElse(
                order -> applyStatus(order, targetStatus, event),
                () -> log.warn("Order {} from payment event not found", event.getOrderId()));
    }

    private void applyStatus(Order order, OrderStatus targetStatus, PaymentStatusEvent event) {
        if (order.getStatus() == OrderStatus.DELIVERED || order.getStatus() == OrderStatus.CANCELLED) {
            log.info("Order {} is in terminal status {}, ignoring payment event {}",
                    order.getId(), order.getStatus(), event.getPaymentId());
            return;
        }
        if (order.getStatus() == targetStatus) {
            log.info("Order {} already has status {}, skipping duplicate event {}",
                    order.getId(), targetStatus, event.getEventId());
            return;
        }
        order.setStatus(targetStatus);
        orderRepository.save(order);
        log.info("Order {} status updated to {} by payment {} ({})",
                order.getId(), targetStatus, event.getPaymentId(), event.getStatus());
    }

    private OrderStatus mapStatus(String paymentStatus) {
        if (paymentStatus == null) {
            return null;
        }
        return switch (paymentStatus.toUpperCase()) {
            case "SUCCESS" -> OrderStatus.PAID;
            case "FAILED" -> OrderStatus.CANCELLED;
            default -> null;
        };
    }
}