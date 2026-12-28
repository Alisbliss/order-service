package com.innowise.orderservice;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.innowise.orderservice.dto.OrderCreateRequest;
import com.innowise.orderservice.dto.OrderItemCreateRequest;
import com.innowise.orderservice.entity.Item;
import com.innowise.orderservice.entity.Order;
import com.innowise.orderservice.entity.OrderStatus;
import com.innowise.orderservice.kafka.event.PaymentCompletedEvent;
import com.innowise.orderservice.repository.ItemRepository;
import com.innowise.orderservice.repository.OrderRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

import static com.github.tomakehurst.wiremock.client.WireMock.exactly;
import static com.github.tomakehurst.wiremock.client.WireMock.moreThanOrExactly;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
public class OrderFlowIntegrationTest {
    static WireMockServer wireMock;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379)
            .waitingFor(Wait.forListeningPort());

    @Container
    static KafkaContainer kafka = new KafkaContainer("apache/kafka:3.7.0");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.cache.type", () -> "redis");
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        registry.add("user-service.url", () -> "http://localhost:" + wireMock.port());
        //let the circuit breaker open after a few failures instead of the default 100 calls
        registry.add("resilience4j.circuitbreaker.instances.userService.minimum-number-of-calls", () -> "5");
    }

    @BeforeAll
    static void startWireMock() {
        wireMock = new WireMockServer(0);
        wireMock.start();
        WireMock.configureFor("localhost", wireMock.port());
    }

    @AfterAll
    static void stopWireMock() {
        wireMock.stop();
    }

    @AfterEach
    void resetWireMock() {
        wireMock.resetAll();
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private OrderRepository orderRepository;
    @Autowired private ItemRepository itemRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private CircuitBreakerRegistry circuitBreakerRegistry;
    @Autowired private KafkaTemplate<String, String> kafkaTemplate;
    @Value("${spring.kafka.topic.payment-events}") private String paymentEventsTopic;

    private String userToken;
    private Long itemId;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("DELETE FROM orders");
        itemRepository.deleteAll();
        Objects.requireNonNull(cacheManager.getCache("userInfo")).clear();
        circuitBreakerRegistry.circuitBreaker("userService").reset();

        Item item = itemRepository.save(Item.builder()
                .name("Mouse").price(new BigDecimal("20.02")).build());
        this.itemId = item.getId();

        when(jwtDecoder.decode(anyString())).thenAnswer(invocation -> {
            String token = invocation.getArgument(0);
            String[] parts = token.split("-");
            Long userId = Long.parseLong(parts[1]);
            String role = parts[2];
            return Jwt.withTokenValue(token)
                    .header("alg", "RS256")
                    .claim("userId", userId)
                    .claim("role", role)
                    .claim("type", "access")
                    .build();
        });
        this.userToken = "token-5-USER";

        //200
        WireMock.stubFor(WireMock.get(WireMock.urlPathMatching("/api/users/[0-9]+"))
                .willReturn(WireMock.aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                        {"id":5,"name":"Alex","surname":"Aleksandrov",
                         "birthDate":"1989-04-08","email":"user@example.com","active":true}
                        """)));
    }

    private String generateToken(Long userId, String role) {
        return "token-" + userId + "-" + role;
    }

    private OrderCreateRequest createRequest() {
        return OrderCreateRequest.builder()
                .items(List.of(OrderItemCreateRequest.builder()
                        .itemId(itemId).quantity(2).build()))
                .build();
    }

    private Order saveOrder(Long userId) {
        Order order = new Order();
        order.setUserId(userId);
        order.setStatus(OrderStatus.CREATED);
        order.setTotalPrice(new BigDecimal("20.02"));
        order.setDeleted(false);
        return orderRepository.save(order);
    }

    //full flow
    @Test
    void fullOrderFlow_shouldCreateGetUpdateDelete() throws Exception {
        //CREATE-201
        String json = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createRequest())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").exists())
                .andExpect(jsonPath("$.userId").value(5))
                .andExpect(jsonPath("$.totalPrice").value(40.04))
                .andExpect(jsonPath("$.user.id").value(5))
                .andExpect(jsonPath("$.items[0].itemName").value("Mouse"))
                .andReturn().getResponse().getContentAsString();

        Long orderId = objectMapper.readTree(json).get("id").asLong();

        //verify user-service called once
        wireMock.verify(moreThanOrExactly(1), WireMock.getRequestedFor(WireMock.urlPathMatching("/api/users/[0-9]+")));

        //GET-200
        mockMvc.perform(get("/api/orders/{id}", orderId)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId))
                .andExpect(jsonPath("$.user.email").value("user@example.com"));

        //UPDATE items while CREATED-200 (USER)
        mockMvc.perform(put("/api/orders/{id}", orderId)
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"items":[{"itemId":%d,"quantity":3}]}
                                """.formatted(itemId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CREATED"))
                .andExpect(jsonPath("$.totalPrice").value(60.06));

        //UPDATE status-200(ADMIN)
        String adminToken = generateToken(1L, "ADMIN");
        mockMvc.perform(put("/api/orders/{id}", orderId)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"PAID"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAID"));

        //DELETE-204
        mockMvc.perform(delete("/api/orders/{id}", orderId)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isNoContent());

        //GET after soft delete-404
        mockMvc.perform(get("/api/orders/{id}", orderId)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isNotFound());
    }

    //401-without token
    @Test
    void create_shouldReturn401WithoutToken() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createRequest())))
                .andExpect(status().isUnauthorized());
    }

    //400-validation
    @Test
    void create_shouldReturn400WhenValidationFails() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[]}"))
                .andExpect(status().isBadRequest());
    }

    //404-order not found
    @Test
    void getById_shouldReturn404WhenNotFound() throws Exception {
        mockMvc.perform(get("/api/orders/{id}", 999)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isNotFound());
    }

    //503 user-service unavailable (WireMock 500)
    @Test
    void create_shouldReturn503WhenUserServiceUnavailable() throws Exception {
        WireMock.stubFor(WireMock.get(WireMock.urlPathMatching("/api/users/[0-9]+"))
                .willReturn(WireMock.aResponse().withStatus(500)));

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createRequest())))
                .andExpect(status().isServiceUnavailable());
    }

    //403-USER on getAll
    @Test
    void getAll_shouldReturn403ForUser() throws Exception {
        mockMvc.perform(get("/api/orders")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
    }

    //cache:user-service response is cached
    @Test
    void createOrder_shouldCacheUserFromUserService() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createRequest())))
                .andExpect(status().isCreated());

        var cache = Objects.requireNonNull(cacheManager.getCache("userInfo"));
        assertThat(cache.get(5L)).isNotNull();
    }

    //graceful degradation: order is returned with a placeholder user
    @Test
    void getById_shouldDegradeGracefullyWhenUserServiceDown() throws Exception {
        Order order = new Order();
        order.setUserId(5L);
        order.setStatus(OrderStatus.CREATED);
        order.setTotalPrice(new BigDecimal("20.02"));
        order.setDeleted(false);
        Order saved = orderRepository.save(order);

        Objects.requireNonNull(cacheManager.getCache("userInfo")).clear();
        WireMock.stubFor(WireMock.get(WireMock.urlPathMatching("/api/users/[0-9]+"))
                .willReturn(WireMock.aResponse().withStatus(500)));

        mockMvc.perform(get("/api/orders/{id}", saved.getId())
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.unavailable").value(true))
                .andExpect(jsonPath("$.user.id").value(5));
    }

    //unknown user-404(not 503)
    @Test
    void create_shouldReturn404WhenUserServiceUserNotFound() throws Exception {
        WireMock.stubFor(WireMock.get(WireMock.urlPathMatching("/api/users/[0-9]+"))
                .willReturn(WireMock.aResponse().withStatus(404)));

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createRequest())))
                .andExpect(status().isNotFound());
    }

    //200-ADMIN on getAll
    @Test
    void getAll_shouldReturn200ForAdmin() throws Exception {
        String adminToken = generateToken(1L, "ADMIN");

        mockMvc.perform(get("/api/orders")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isArray());
    }

    //403-USER cannot change the status
    @Test
    void update_shouldReturn403WhenUserChangesStatus() throws Exception {
        Long orderId = createOrderAsUser();

        mockMvc.perform(put("/api/orders/{id}", orderId)
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PAID\"}"))
                .andExpect(status().isForbidden());
    }

    //403-USER cannot change items once the order is no longer CREATED
    @Test
    void update_shouldReturn403WhenUserChangesItemsAfterCreated() throws Exception {
        Long orderId = createOrderAsUser();
        String adminToken = generateToken(1L, "ADMIN");

        mockMvc.perform(put("/api/orders/{id}", orderId)
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PAID\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(put("/api/orders/{id}", orderId)
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"items":[{"itemId":%d,"quantity":5}]}
                                """.formatted(itemId)))
                .andExpect(status().isForbidden());
    }

    //200-USER can cancel their own order
    @Test
    void update_shouldAllowUserToCancel() throws Exception {
        Long orderId = createOrderAsUser();

        mockMvc.perform(put("/api/orders/{id}", orderId)
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CANCELLED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    //soft delete
    @Test
    void delete_shouldSoftDeleteOrderAndKeepItems() throws Exception {
        Long orderId = createOrderAsUser();

        mockMvc.perform(delete("/api/orders/{id}", orderId)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isNoContent());

        //order is soft-deleted (no longer returned)
        mockMvc.perform(get("/api/orders/{id}", orderId)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isNotFound());

        //the order row is kept with deleted=true and its items are not physically removed
        Boolean deleted = jdbcTemplate.queryForObject(
                "SELECT deleted FROM orders WHERE id = ?", Boolean.class, orderId);
        assertThat(deleted).isTrue();
        Integer items = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM order_items WHERE order_id = ?", Integer.class, orderId);
        assertThat(items).isEqualTo(1);
        Boolean itemDeleted = jdbcTemplate.queryForObject(
                "SELECT deleted FROM order_items WHERE order_id = ?", Boolean.class, orderId);
        assertThat(itemDeleted).isTrue();
    }

    //cache-miss: the first request goes to user-service
    @Test
    void createOrder_shouldHitUserServiceOnCacheMiss() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createRequest())))
                .andExpect(status().isCreated());

        wireMock.verify(exactly(1),
                WireMock.getRequestedFor(WireMock.urlPathMatching("/api/users/[0-9]+")));
    }

    //cache-hit: the second request for the same user is served from the cache
    @Test
    void createOrder_shouldServeFromCacheOnCacheHit() throws Exception {
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/orders")
                            .header("Authorization", "Bearer " + userToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createRequest())))
                    .andExpect(status().isCreated());
        }

        //two orders created, but user-service was called only once
        wireMock.verify(exactly(1),
                WireMock.getRequestedFor(WireMock.urlPathMatching("/api/users/[0-9]+")));
    }

    //circuit breaker: repeated failures open the breaker, then the fallback is used
    @Test
    void circuitBreaker_shouldOpenAfterRepeatedFailures() throws Exception {
        Order order = saveOrder(5L);
        WireMock.stubFor(WireMock.get(WireMock.urlPathMatching("/api/users/[0-9]+"))
                .willReturn(WireMock.aResponse().withStatus(500)));

        for (int i = 0; i < 5; i++) {
            mockMvc.perform(get("/api/orders/{id}", order.getId())
                            .header("Authorization", "Bearer " + userToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.user.unavailable").value(true));
        }

        CircuitBreaker breaker = circuitBreakerRegistry.circuitBreaker("userService");
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    //403-USER on another user's order
    @Test
    void getById_shouldReturn403ForAnotherUsersOrder() throws Exception {
        Order order = saveOrder(5L);
        String otherUserToken = generateToken(7L, "USER");

        mockMvc.perform(get("/api/orders/{id}", order.getId())
                        .header("Authorization", "Bearer " + otherUserToken))
                .andExpect(status().isForbidden());
    }

    //GET user/{userId}: ADMIN only - a USER is forbidden, even for their own id
    @Test
    void getByUserId_shouldReturn403ForUser() throws Exception {
        saveOrder(5L);

        mockMvc.perform(get("/api/orders/user/{userId}", 5)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
    }

    //GET user/{userId}: another user-403
    @Test
    void getByUserId_shouldReturn403ForAnotherUser() throws Exception {
        mockMvc.perform(get("/api/orders/user/{userId}", 7)
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
    }

    //GET user/{userId}: admin-200 (paginated)
    @Test
    void getByUserId_shouldReturn200ForAdmin() throws Exception {
        saveOrder(7L);
        String adminToken = generateToken(1L, "ADMIN");

        mockMvc.perform(get("/api/orders/user/{userId}", 7)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].userId").value(7));
    }

    //Kafka: the listener updates the order status
    @Test
    void onPaymentCompleted_shouldMarkOrderPaidOnSuccess() throws Exception {
        Order order = saveOrder(5L);
        publishPaymentCompleted(order.getId(), "SUCCESS");

        awaitOrderStatus(order.getId(), OrderStatus.PAID);
    }

    @Test
    void onPaymentCompleted_shouldMarkOrderPaymentFailedOnFailure() throws Exception {
        Order order = saveOrder(5L);
        publishPaymentCompleted(order.getId(), "FAILED");

        awaitOrderStatus(order.getId(), OrderStatus.PAYMENT_FAILED);
    }

    //Kafka: a malformed record must not break the consumer
    @Test
    void onPaymentCompleted_shouldSurviveMalformedRecordAndProcessNext() throws Exception {
        Order order = saveOrder(5L);
        kafkaTemplate.send(paymentEventsTopic, String.valueOf(order.getId()), "{not-a-valid-json");
        publishPaymentCompleted(order.getId(), "SUCCESS");

        awaitOrderStatus(order.getId(), OrderStatus.PAID);
    }

    private void publishPaymentCompleted(Long orderId, String status) throws Exception {
        PaymentCompletedEvent event = PaymentCompletedEvent.builder()
                .eventId("event-" + orderId)
                .eventType("PAYMENT_COMPLETED")
                .paymentId("payment-" + orderId)
                .orderId(orderId)
                .userId(5L)
                .status(status)
                .build();
        //order-service has no producer config, KafkaTemplate publish the same JSON that payment-service's producer emits
        kafkaTemplate.send(paymentEventsTopic, String.valueOf(orderId),
                objectMapper.writeValueAsString(event));
    }

    private void awaitOrderStatus(Long orderId, OrderStatus expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        OrderStatus current = null;
        while (System.currentTimeMillis() < deadline) {
            current = orderRepository.findById(orderId).map(Order::getStatus).orElse(null);
            if (current == expected) {
                return;
            }
            Thread.sleep(250);
        }
        fail("Order " + orderId + " did not reach " + expected + " (was " + current + ")");
    }

    private Long createOrderAsUser() throws Exception {
        String json = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createRequest())))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(json).get("id").asLong();
    }
}