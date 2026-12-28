package com.innowise.orderservice.kafka;

import com.innowise.orderservice.kafka.event.PaymentCompletedEvent;
import com.innowise.orderservice.service.OrderService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class PaymentEventConsumerTest {

    @Mock private OrderService orderService;
    @InjectMocks private PaymentEventConsumer consumer;

    private PaymentCompletedEvent event(Long orderId, String status) {
        return PaymentCompletedEvent.builder()
                .eventId("e1").eventType("PAYMENT_COMPLETED")
                .paymentId("p1").orderId(orderId).status(status)
                .build();
    }

    @Test
    void onPaymentCompleted_shouldDelegateToOrderService() {
        consumer.onPaymentCompleted(event(1L, "SUCCESS"));

        verify(orderService).applyPaymentResult(1L, "SUCCESS");
    }

    @Test
    void onPaymentCompleted_shouldSkipWhenEventNullOrWithoutOrderId() {
        consumer.onPaymentCompleted(null);
        consumer.onPaymentCompleted(event(null, "SUCCESS"));

        verifyNoInteractions(orderService);
    }
}
