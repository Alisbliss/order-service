package com.innowise.orderservice.service;

import com.innowise.orderservice.client.UserServiceClient;
import com.innowise.orderservice.dto.OrderCreateRequest;
import com.innowise.orderservice.dto.OrderItemCreateRequest;
import com.innowise.orderservice.dto.OrderResponse;
import com.innowise.orderservice.dto.OrderUpdateRequest;
import com.innowise.orderservice.dto.UserInfoResponse;
import com.innowise.orderservice.entity.Item;
import com.innowise.orderservice.entity.Order;
import com.innowise.orderservice.entity.OrderItem;
import com.innowise.orderservice.entity.OrderStatus;
import com.innowise.orderservice.exception.BusinessException;
import com.innowise.orderservice.exception.ResourceNotFoundException;
import com.innowise.orderservice.exception.UserServiceUnavailableException;
import com.innowise.orderservice.mapper.OrderItemMapper;
import com.innowise.orderservice.mapper.OrderMapper;
import com.innowise.orderservice.repository.ItemRepository;
import com.innowise.orderservice.repository.OrderRepository;
import com.innowise.orderservice.service.impl.OrderServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderServiceImplTest {

    @Mock private OrderRepository orderRepository;
    @Mock private ItemRepository itemRepository;
    @Mock private OrderMapper orderMapper;
    @Mock private OrderItemMapper orderItemMapper;
    @Mock private UserServiceClient userServiceClient;
    @Mock private TransactionTemplate transactionTemplate;
    @InjectMocks private OrderServiceImpl orderService;

    @BeforeEach
    void runCallbacksOfTransactionTemplate() {
        lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(null);
        });
    }

    private OrderCreateRequest createRequest() {
        return OrderCreateRequest.builder()
                .items(List.of(
                        OrderItemCreateRequest.builder().itemId(1L).quantity(2).build()
                ))
                .build();
    }

    private UserInfoResponse userInfo() {
        return UserInfoResponse.builder()
                .id(5L).name("Alex").surname("Aleksandrov")
                .birthDate(LocalDate.of(1989, 4, 8))
                .email("user@example.com").active(true)
                .build();
    }

    private Item item(Long id, String price) {
        Item i = new Item();
        i.setId(id);
        i.setName("Mouse");
        i.setPrice(new BigDecimal(price));
        return i;
    }

    private Order orderWithItems(Long id, Long userId) {
        Order o = new Order();
        o.setId(id);
        o.setUserId(userId);
        o.setStatus(OrderStatus.CREATED);
        o.setDeleted(false);
        OrderItem oi = new OrderItem();
        oi.setId(10L);
        oi.setItem(item(1L, "20.02"));
        oi.setQuantity(2);
        oi.setOrder(o);
        o.setItems(new ArrayList<>(List.of(oi)));
        return o;
    }

    private OrderResponse mappedResponse(Long userId) {
        OrderResponse response = new OrderResponse();
        response.setUserId(userId);
        return response;
    }

    //create
    @Test
    void create_shouldCallUserServiceAndSaveOrder() {
        OrderCreateRequest req = createRequest();
        UserInfoResponse user = userInfo();
        Order mapped = new Order();
        OrderItem oi = new OrderItem();
        oi.setItem(item(1L, "0"));
        oi.setQuantity(2);
        mapped.setItems(new ArrayList<>(List.of(oi)));

        when(userServiceClient.getById(5L)).thenReturn(user);
        when(orderMapper.toEntity(req)).thenReturn(mapped);
        when(itemRepository.findById(1L)).thenReturn(Optional.of(item(1L, "20.02")));
        when(orderRepository.save(mapped)).thenReturn(mapped);
        OrderResponse response = new OrderResponse();
        when(orderMapper.toResponse(mapped)).thenReturn(response);

        OrderResponse result = orderService.create(5L, req);

        assertThat(result).isSameAs(response);
        assertThat(mapped.getUserId()).isEqualTo(5L);
        assertThat(mapped.getStatus()).isEqualTo(OrderStatus.CREATED);
        assertThat(mapped.getTotalPrice()).isEqualByComparingTo("40.04");
        verify(orderRepository).save(mapped);
    }

    @Test
    void create_shouldThrowWhenItemsEmpty() {
        OrderCreateRequest req = createRequest();
        req.setItems(List.of());
        Order mapped = new Order();
        mapped.setItems(new ArrayList<>());

        when(userServiceClient.getById(5L)).thenReturn(userInfo());
        when(orderMapper.toEntity(req)).thenReturn(mapped);

        assertThatThrownBy(() -> orderService.create(5L, req))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("at least one item");
        verify(orderRepository, never()).save(any());
    }

    @Test
    void create_shouldThrowWhenItemNotFound() {
        OrderCreateRequest req = createRequest();
        Order mapped = new Order();
        OrderItem oi = new OrderItem();
        oi.setItem(item(99L, "0"));
        oi.setQuantity(1);
        mapped.setItems(new ArrayList<>(List.of(oi)));

        when(userServiceClient.getById(5L)).thenReturn(userInfo());
        when(orderMapper.toEntity(req)).thenReturn(mapped);
        when(itemRepository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> orderService.create(5L, req))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Item not found: 99");
    }

    @Test
    void create_shouldThrowWhenQuantityInvalid() {
        OrderCreateRequest req = createRequest();
        Order mapped = new Order();
        OrderItem oi = new OrderItem();
        oi.setItem(item(1L, "0"));
        oi.setQuantity(0);
        mapped.setItems(new ArrayList<>(List.of(oi)));

        when(userServiceClient.getById(5L)).thenReturn(userInfo());
        when(orderMapper.toEntity(req)).thenReturn(mapped);

        assertThatThrownBy(() -> orderService.create(5L, req))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Quantity must be positive");
    }

    //getById
    @Test
    void getById_shouldReturnOrderWithUser() {
        Order order = orderWithItems(1L, 5L);
        UserInfoResponse user = userInfo();
        OrderResponse response = new OrderResponse();
        response.setUserId(5L);

        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        when(userServiceClient.getById(5L)).thenReturn(user);
        when(orderMapper.toResponse(order)).thenReturn(response);
        OrderResponse result = orderService.getById(1L);

        assertThat(result).isSameAs(response);
        verify(userServiceClient).getById(5L);
    }

    @Test
    void getById_shouldThrowWhenNotFound() {
        when(orderRepository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> orderService.getById(99L))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Order not found: 99");
    }

    //getAll
    @Test
    void getAll_shouldReturnPageWithUserInfo() {
        Pageable pageable = PageRequest.of(0, 10);
        Order order = orderWithItems(1L, 5L);
        Page<Order> page = new PageImpl<>(List.of(order), pageable, 1);
        UserInfoResponse user = userInfo();
        OrderResponse response = new OrderResponse();
        response.setUserId(5L);

        when(orderRepository.findAll(any(org.springframework.data.jpa.domain.Specification.class), eq(pageable)))
                .thenReturn(page);
        when(userServiceClient.getById(5L)).thenReturn(user);
        when(orderMapper.toResponse(order)).thenReturn(response);

        Page<OrderResponse> result = orderService.getAll(null, null, null, pageable);

        assertThat(result.getTotalElements()).isEqualTo(1);
        assertThat(result.getContent().get(0)).isSameAs(response);
    }

    //lists: a page of orders fetches each distinct user only once
    @Test
    void getAll_shouldFetchEachDistinctUserOnce() {
        Pageable pageable = PageRequest.of(0, 20);
        Order o1 = orderWithItems(1L, 5L);
        Order o2 = orderWithItems(2L, 5L);
        Order o3 = orderWithItems(3L, 6L);
        Page<Order> page = new PageImpl<>(List.of(o1, o2, o3), pageable, 3);

        when(orderRepository.findAll(any(org.springframework.data.jpa.domain.Specification.class), eq(pageable)))
                .thenReturn(page);
        when(userServiceClient.getById(5L)).thenReturn(userInfo());
        when(userServiceClient.getById(6L)).thenReturn(UserInfoResponse.builder().id(6L).build());
        when(orderMapper.toResponse(any(Order.class))).thenAnswer(invocation -> {
            Order source = invocation.getArgument(0);
            OrderResponse mapped = new OrderResponse();
            mapped.setUserId(source.getUserId());
            return mapped;
        });

        Page<OrderResponse> result = orderService.getAll(null, null, null, pageable);

        assertThat(result.getTotalElements()).isEqualTo(3);
        verify(userServiceClient, times(1)).getById(5L);
        verify(userServiceClient, times(1)).getById(6L);
        verify(userServiceClient, times(2)).getById(anyLong());
    }

    //getByUserId
    @Test
    void getByUserId_shouldReturnPageWithUserInfo() {
        Pageable pageable = PageRequest.of(0, 20);
        Order order = orderWithItems(1L, 5L);
        UserInfoResponse user = userInfo();
        OrderResponse response = new OrderResponse();
        response.setUserId(5L);
        Page<Order> page = new PageImpl<>(List.of(order), pageable, 1);

        when(orderRepository.findAllByUserId(5L, pageable)).thenReturn(page);
        when(userServiceClient.getById(5L)).thenReturn(user);
        when(orderMapper.toResponse(order)).thenReturn(response);

        Page<OrderResponse> result = orderService.getByUserId(5L, pageable);

        assertThat(result.getContent()).hasSize(1);
        assertThat(result.getContent().get(0)).isSameAs(response);
    }

    //lists: each distinct user is fetched only once
    @Test
    void getByUserId_shouldFetchEachDistinctUserOnce() {
        Pageable pageable = PageRequest.of(0, 20);
        Order o1 = orderWithItems(1L, 5L);
        Order o2 = orderWithItems(2L, 5L);
        Order o3 = orderWithItems(3L, 6L);
        Page<Order> page = new PageImpl<>(List.of(o1, o2, o3), pageable, 3);

        when(orderRepository.findAllByUserId(5L, pageable)).thenReturn(page);
        when(userServiceClient.getById(5L)).thenReturn(userInfo());
        when(userServiceClient.getById(6L)).thenReturn(UserInfoResponse.builder().id(6L).build());
        when(orderMapper.toResponse(any(Order.class))).thenAnswer(invocation -> {
            Order source = invocation.getArgument(0);
            OrderResponse mapped = new OrderResponse();
            mapped.setUserId(source.getUserId());
            return mapped;
        });

        Page<OrderResponse> result = orderService.getByUserId(5L, pageable);

        assertThat(result.getContent()).hasSize(3);
        verify(userServiceClient, times(1)).getById(5L);
        verify(userServiceClient, times(1)).getById(6L);
        verify(userServiceClient, times(2)).getById(anyLong());
    }

    //update
    @Test
    void update_shouldUpdateStatusAndRecalculateTotal() {
        Order order = orderWithItems(1L, 5L);
        OrderUpdateRequest req = OrderUpdateRequest.builder()
                .status(OrderStatus.PAID)
                .items(List.of(OrderItemCreateRequest.builder().itemId(1L).quantity(3).build()))
                .build();

        OrderItem newOi = new OrderItem();
        newOi.setItem(item(1L, "0"));
        newOi.setQuantity(3);

        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        when(orderItemMapper.toEntity(any(OrderItemCreateRequest.class))).thenReturn(newOi);
        when(itemRepository.findById(1L)).thenReturn(Optional.of(item(1L, "20.02")));
        when(orderRepository.save(order)).thenReturn(order);
        when(userServiceClient.getById(5L)).thenReturn(userInfo());
        when(orderMapper.toResponse(order)).thenReturn(mappedResponse(5L));
        orderService.update(1L, req, true);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(order.getTotalPrice()).isEqualByComparingTo("60.06");
        verify(orderRepository).save(order);
    }

    @Test
    void update_shouldThrowWhenNotFound() {
        when(orderRepository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> orderService.update(99L, new OrderUpdateRequest(), true))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void update_shouldThrowWhenItemsEmpty() {
        Order order = orderWithItems(1L, 5L);
        OrderUpdateRequest req = OrderUpdateRequest.builder().items(List.of()).build();

        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));

        assertThatThrownBy(() -> orderService.update(1L, req, true))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("at least one item");
        verify(orderRepository, never()).save(any());
    }

    //update: USER restrictions(isAdmin=false)
    @Test
    void update_shouldThrowWhenUserChangesStatusToPaid() {
        Order order = orderWithItems(1L, 5L);
        OrderUpdateRequest req = OrderUpdateRequest.builder().status(OrderStatus.PAID).build();

        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));

        assertThatThrownBy(() -> orderService.update(1L, req, false))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("Only an administrator");
        verify(orderRepository, never()).save(any());
    }

    @Test
    void update_shouldThrowWhenUserChangesItemsAfterCreated() {
        Order order = orderWithItems(1L, 5L);
        order.setStatus(OrderStatus.PAID);
        OrderUpdateRequest req = OrderUpdateRequest.builder()
                .items(List.of(OrderItemCreateRequest.builder().itemId(1L).quantity(3).build()))
                .build();

        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));

        assertThatThrownBy(() -> orderService.update(1L, req, false))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("CREATED");
        verify(orderRepository, never()).save(any());
    }

    @Test
    void update_shouldAllowUserToCancel() {
        Order order = orderWithItems(1L, 5L);
        OrderUpdateRequest req = OrderUpdateRequest.builder().status(OrderStatus.CANCELLED).build();

        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        when(orderRepository.save(order)).thenReturn(order);
        when(userServiceClient.getById(5L)).thenReturn(userInfo());
        when(orderMapper.toResponse(order)).thenReturn(mappedResponse(5L));

        orderService.update(1L, req, false);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        verify(orderRepository).save(order);
    }

    @Test
    void update_shouldAllowUserToChangeItemsWhileCreated() {
        Order order = orderWithItems(1L, 5L);
        OrderUpdateRequest req = OrderUpdateRequest.builder()
                .items(List.of(OrderItemCreateRequest.builder().itemId(1L).quantity(3).build()))
                .build();

        OrderItem newOi = new OrderItem();
        newOi.setItem(item(1L, "0"));
        newOi.setQuantity(3);

        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        when(orderItemMapper.toEntity(any(OrderItemCreateRequest.class))).thenReturn(newOi);
        when(itemRepository.findById(1L)).thenReturn(Optional.of(item(1L, "20.02")));
        when(orderRepository.save(order)).thenReturn(order);
        when(userServiceClient.getById(5L)).thenReturn(userInfo());
        when(orderMapper.toResponse(order)).thenReturn(mappedResponse(5L));

        orderService.update(1L, req, false);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.CREATED);
        assertThat(order.getTotalPrice()).isEqualByComparingTo("60.06");
        verify(orderRepository).save(order);
    }

    //delete
    @Test
    void delete_shouldCallRepositoryDelete() {
        Order order = orderWithItems(1L, 5L);
        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        orderService.delete(1L);

        verify(orderRepository).delete(order);
    }

    @Test
    void delete_shouldThrowWhenNotFound() {
        when(orderRepository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> orderService.delete(99L))
                .isInstanceOf(ResourceNotFoundException.class);
        verify(orderRepository, never()).delete(any(Order.class));
    }

    //circuit breaker fallback
    @Test
    void create_shouldPropagateUserServiceUnavailable() {
        OrderCreateRequest req = createRequest();
        when(userServiceClient.getById(5L))
                .thenThrow(new UserServiceUnavailableException("down"));

        assertThatThrownBy(() -> orderService.create(5L, req))
                .isInstanceOf(UserServiceUnavailableException.class);
        verify(orderRepository, never()).save(any());
    }

    //applyPaymentResult(Kafka listener delegates here)
    private Order orderWithStatus(Long id, OrderStatus status) {
        Order order = new Order();
        order.setId(id);
        order.setUserId(5L);
        order.setStatus(status);
        return order;
    }

    @Test
    void applyPaymentResult_shouldSetPaidOnSuccess() {
        Order order = orderWithStatus(1L, OrderStatus.CREATED);
        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        orderService.applyPaymentResult(1L, "SUCCESS");

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        verify(orderRepository).save(order);
    }

    @Test
    void applyPaymentResult_shouldSetPaymentFailedOnFailure() {
        Order order = orderWithStatus(1L, OrderStatus.CREATED);
        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        orderService.applyPaymentResult(1L, "FAILED");

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAYMENT_FAILED);
        verify(orderRepository).save(order);
    }

    @Test
    void applyPaymentResult_shouldAllowRetryAfterPaymentFailed() {
        Order order = orderWithStatus(1L, OrderStatus.PAYMENT_FAILED);
        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        orderService.applyPaymentResult(1L, "SUCCESS");

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        verify(orderRepository).save(order);
    }

    @Test
    void applyPaymentResult_shouldIgnoreTerminalStatus() {
        Order order = orderWithStatus(1L, OrderStatus.CANCELLED);
        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        orderService.applyPaymentResult(1L, "SUCCESS");

        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        verify(orderRepository, never()).save(any());
    }

    @Test
    void applyPaymentResult_shouldIgnoreDuplicateStatus() {
        Order order = orderWithStatus(1L, OrderStatus.PAID);
        when(orderRepository.findById(1L)).thenReturn(Optional.of(order));
        orderService.applyPaymentResult(1L, "SUCCESS");

        verify(orderRepository, never()).save(any());
    }

    @Test
    void applyPaymentResult_shouldDoNothingForUnsupportedStatus() {
        orderService.applyPaymentResult(1L, "PENDING");

        verify(orderRepository, never()).findById(anyLong());
        verify(orderRepository, never()).save(any());
    }

    @Test
    void applyPaymentResult_shouldDoNothingWhenOrderNotFound() {
        when(orderRepository.findById(99L)).thenReturn(Optional.empty());
        orderService.applyPaymentResult(99L, "SUCCESS");

        verify(orderRepository, never()).save(any());
    }
}