package com.innowise.orderservice.security;

import com.innowise.orderservice.service.OrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

@Component("orderSecurity")
@RequiredArgsConstructor
public class OrderSecurity {

    private final OrderService orderService;

    public boolean isCurrentUser(Authentication authentication, String userEmail) {
        Long userId = currentUserId(authentication);
        return userId != null && orderService.isCurrentUser(userEmail, userId);
    }

    public boolean isOwner(Authentication authentication, Long orderId) {
        Long userId = currentUserId(authentication);
        return userId != null && orderService.isOrderOwner(orderId, userId);
    }

    public boolean isSelf(Authentication authentication, Long userId) {
        Long currentUserId = currentUserId(authentication);
        return userId != null && userId.equals(currentUserId);
    }

    private Long currentUserId(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)) {
            return null;
        }
        String claim = jwt.getClaimAsString("userId");
        if (claim == null || claim.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(claim);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
