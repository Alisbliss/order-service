package com.innowise.orderservice.client;

import com.innowise.orderservice.dto.UserInfoResponse;
import feign.FeignException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class UserServiceClient {
    private static final Logger log = LoggerFactory.getLogger(UserServiceClient.class);
    private final UserClient userClient;

    @Cacheable(value = "users", key = "#email", unless = "#result.unavailable")
    @CircuitBreaker(name = "userService", fallbackMethod = "fallbackGetByEmail")
    public UserInfoResponse getByEmail(String email) {
        return userClient.getByEmail(email);
    }

    private UserInfoResponse fallbackGetByEmail(String email, Throwable t) {
        if (t instanceof FeignException.NotFound || t instanceof FeignException.UnprocessableEntity) {
            throw (FeignException) t;
        }
        log.warn("user-service unavailable for email={}: {}", email, t.getMessage(), t);
        return UserInfoResponse.builder()
                .email(email)
                .unavailable(true)
                .build();
    }
}
