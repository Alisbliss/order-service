package com.innowise.orderservice.kafka;

import com.innowise.orderservice.entity.Order;
import com.innowise.orderservice.entity.OrderStatus;
import com.innowise.orderservice.kafka.event.PaymentCompletedEvent;
import com.innowise.orderservice.repository.OrderRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentEventConsumerTest {

    @Mock private OrderRepository orderRepository;
    @InjectMocks private PaymentEventConsumer consumer;

    private Order order(Long id, OrderStatus status) {
        Order order = new Order();
        order.setId(id);
        order.setUserId(5L);
        order.setStatus(status);
        return order;
    }

    private PaymentCompletedEvent event(Long orderId, String status) {
        return PaymentCompletedEvent.builder()
                .eventId("e1").eventType("PAYMENT_COMPLETED")
                .paymentId("p1").orderId(orderId).status(status)
                .build();
    }

    @Test
    void onPaymentCompleted_shouldMarkOrderPaidForSuccess() {
        Order order = order(1L, OrderStatus.CREATED);
        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        consumer.onPaymentCompleted(event(1L, "SUCCESS"));

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        verify(orderRepository).save(order);
    }

    @Test
    void onPaymentCompleted_shouldMarkOrderPaymentFailedForFailed() {
        Order order = order(1L, OrderStatus.CREATED);
        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        consumer.onPaymentCompleted(event(1L, "FAILED"));

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAYMENT_FAILED);
        verify(orderRepository).save(order);
    }

    @Test
    void onPaymentCompleted_shouldAllowRetryAfterPaymentFailed() {
        Order order = order(1L, OrderStatus.PAYMENT_FAILED);
        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        consumer.onPaymentCompleted(event(1L, "SUCCESS"));

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        verify(orderRepository).save(order);
    }

    @Test
    void onPaymentCompleted_shouldIgnoreDuplicateStatus() {
        Order order = order(1L, OrderStatus.PAID);
        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        consumer.onPaymentCompleted(event(1L, "SUCCESS"));

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        verify(orderRepository, never()).save(any());
    }

    @Test
    void onPaymentCompleted_shouldIgnoreTerminalStatus() {
        Order order = order(1L, OrderStatus.DELIVERED);
        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        consumer.onPaymentCompleted(event(1L, "FAILED"));

        assertThat(order.getStatus()).isEqualTo(OrderStatus.DELIVERED);
        verify(orderRepository, never()).save(any());
    }

    @Test
    void onPaymentCompleted_shouldSkipWhenEventNullOrWithoutOrderId() {
        consumer.onPaymentCompleted(null);
        consumer.onPaymentCompleted(event(null, "SUCCESS"));

        verifyNoInteractions(orderRepository);
    }

    @Test
    void onPaymentCompleted_shouldSkipUnsupportedStatus() {
        consumer.onPaymentCompleted(event(1L, "PENDING"));

        verifyNoInteractions(orderRepository);
    }

    @Test
    void onPaymentCompleted_shouldDoNothingWhenOrderNotFound() {
        when(orderRepository.findById(99L)).thenReturn(Optional.empty());
        consumer.onPaymentCompleted(event(99L, "SUCCESS"));

        verify(orderRepository, never()).save(any());
    }
}
