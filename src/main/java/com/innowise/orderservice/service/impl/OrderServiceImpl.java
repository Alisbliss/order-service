package com.innowise.orderservice.service.impl;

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
import com.innowise.orderservice.exception.ItemNotFoundException;
import com.innowise.orderservice.exception.ResourceNotFoundException;
import com.innowise.orderservice.exception.UserServiceUnavailableException;
import com.innowise.orderservice.mapper.OrderItemMapper;
import com.innowise.orderservice.mapper.OrderMapper;
import com.innowise.orderservice.repository.ItemRepository;
import com.innowise.orderservice.repository.OrderRepository;
import com.innowise.orderservice.repository.specification.OrderSpecification;
import com.innowise.orderservice.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service("orderService")
@RequiredArgsConstructor
public class OrderServiceImpl implements OrderService {
    private final OrderRepository orderRepository;
    private final ItemRepository itemRepository;
    private final OrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final UserServiceClient userServiceClient;
    private final TransactionTemplate transactionTemplate;

    @Override
    public OrderResponse create(Long userId, OrderCreateRequest request) {
        UserInfoResponse user = userServiceClient.getById(userId);
        if (Boolean.TRUE.equals(user.getUnavailable())) {
            throw new UserServiceUnavailableException(
                    "Cannot create order: user info is temporarily unavailable for id " + userId);
        }
        OrderResponse response = transactionTemplate.execute(status -> {
            Order order = orderMapper.toEntity(request);
            order.setUserId(userId);
            order.setStatus(OrderStatus.CREATED);
            order.setDeleted(false);
            order.setTotalPrice(recalculateTotal(order));
            return orderMapper.toResponse(orderRepository.save(order));
        });
        return attachUser(response, user);
    }

    @Override
    public OrderResponse getById(Long id) {
        OrderResponse response = transactionTemplate.execute(status -> {
            Order order = orderRepository.findById(id).orElseThrow(()
                    -> new ResourceNotFoundException("Order not found: " + id));
            return orderMapper.toResponse(order);
        });
        UserInfoResponse user = userServiceClient.getById(response.getUserId());
        return attachUser(response, user);
    }

    @Override
    public Page<OrderResponse> getAll(LocalDateTime from, LocalDateTime to,
                              Collection<OrderStatus> statuses, Pageable pageable) {
        Page<OrderResponse> responses = transactionTemplate.execute(status ->
                orderRepository.findAll(OrderSpecification.filter(from, to, statuses), pageable)
                        .map(orderMapper::toResponse));
        Map<Long, UserInfoResponse> users = loadUsers(
                responses.getContent().stream().map(OrderResponse::getUserId).toList());
        responses.forEach(response -> attachUser(response, users.get(response.getUserId())));
        return responses;
    }

    @Override
    public List<OrderResponse> getByUserId(Long userId) {
        List<OrderResponse> responses = transactionTemplate.execute(status ->
                orderRepository.findAllByUserId(userId).stream()
                        .map(orderMapper::toResponse)
                        .toList());
        Map<Long, UserInfoResponse> users = loadUsers(
                responses.stream().map(OrderResponse::getUserId).toList());
        responses.forEach(response -> attachUser(response, users.get(response.getUserId())));
        return responses;
    }

    private Map<Long, UserInfoResponse> loadUsers(List<Long> userIds) {
        return userIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toMap(Function.identity(), userServiceClient::getById));
    }

    @Override
    public OrderResponse update(Long id, OrderUpdateRequest updateRequest, boolean isAdmin) {
        OrderResponse response = transactionTemplate.execute(status -> {
            Order order = orderRepository.findById(id).orElseThrow(()
                    -> new ResourceNotFoundException("Order not found: " + id));
            if (!isAdmin) {
                enforceUserRestrictions(order, updateRequest);
            }
            if (updateRequest.getStatus() != null) {
                order.setStatus(updateRequest.getStatus());
            }
            if (updateRequest.getItems() != null) {
                if (updateRequest.getItems().isEmpty()) {
                    throw new BusinessException("Order must contain at least one item");
                }
                order.getItems().clear();
                for (OrderItemCreateRequest itemReq : updateRequest.getItems()) {
                    OrderItem orderItem = orderItemMapper.toEntity(itemReq);
                    order.getItems().add(orderItem);
                }
                order.setTotalPrice(recalculateTotal(order));
            }
            return orderMapper.toResponse(orderRepository.save(order));
        });
        UserInfoResponse user = userServiceClient.getById(response.getUserId());
        return attachUser(response, user);
    }

    @Override
    @Transactional
    public void delete(Long id) {
        Order order = orderRepository.findById(id).orElseThrow(()
                        -> new ResourceNotFoundException("Order not found: " + id));
        orderRepository.delete(order);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isOrderOwner(Long orderId, Long userId) {
        if (orderId == null || userId == null) {
            return false;
        }
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found: " + orderId));
        return order.getUserId().equals(userId);
    }

    @Override
    @Transactional
    public void applyPaymentResult(Long orderId, String paymentStatus) {
        OrderStatus targetStatus = mapPaymentStatus(paymentStatus);
        if (targetStatus == null) {
            log.warn("Unsupported payment status '{}' for order {}", paymentStatus, orderId);
            return;
        }
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            log.warn("Order {} from payment event not found", orderId);
            return;
        }
        if (order.getStatus() == OrderStatus.DELIVERED || order.getStatus() == OrderStatus.CANCELLED) {
            log.info("Order {} is in terminal status {}, ignoring payment result '{}'",
                    orderId, order.getStatus(), paymentStatus);
            return;
        }
        if (order.getStatus() == targetStatus) {
            log.info("Order {} already has status {}, skipping duplicate payment result", orderId, targetStatus);
            return;
        }
        order.setStatus(targetStatus);
        orderRepository.save(order);
        log.info("Order {} status updated to {} by payment result '{}'", orderId, targetStatus, paymentStatus);
    }

    private OrderStatus mapPaymentStatus(String paymentStatus) {
        if (paymentStatus == null) {
            return null;
        }
        return switch (paymentStatus.toUpperCase()) {
            case "SUCCESS" -> OrderStatus.PAID;
            case "FAILED" -> OrderStatus.PAYMENT_FAILED;
            default -> null;
        };
    }

    private void enforceUserRestrictions(Order order, OrderUpdateRequest request) {
        if (request.getStatus() != null && request.getStatus() != OrderStatus.CANCELLED) {
            throw new AccessDeniedException(
                    "Only an administrator can change the order status to " + request.getStatus());
        }
        if (request.getItems() != null && order.getStatus() != OrderStatus.CREATED) {
            throw new AccessDeniedException(
                    "Order items can only be modified while the order is in CREATED status");
        }
    }

    private BigDecimal recalculateTotal(Order order) {
        if (order.getItems() == null || order.getItems().isEmpty()) {
            throw new BusinessException("Order must contain at least one item");
        }
        BigDecimal total = BigDecimal.ZERO;
        for (OrderItem orderItem : order.getItems()) {
            if (orderItem.getItem() == null || orderItem.getItem().getId() == null) {
                throw new BusinessException("Order item must reference an existing item");
            }
            if (orderItem.getQuantity() == null || orderItem.getQuantity() <= 0) {
                throw new BusinessException("Quantity must be positive");
            }
            Item item = itemRepository.findById(orderItem.getItem().getId()).orElseThrow(()
                    -> new ItemNotFoundException("Item not found: " + orderItem.getItem().getId()));
            orderItem.setItem(item);
            orderItem.setOrder(order);
            total = total.add(item.getPrice().multiply(BigDecimal.valueOf(orderItem.getQuantity())));
        }
        return total;
    }

    private OrderResponse attachUser(OrderResponse response, UserInfoResponse user) {
        if (Boolean.TRUE.equals(user.getUnavailable())) {
            user.setId(response.getUserId());
        }
        response.setUser(user);
        return response;
    }
}
