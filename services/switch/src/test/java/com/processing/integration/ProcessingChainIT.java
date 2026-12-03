package com.processing.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.processing.Application;
import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.common.dto.authorization.AuthorizationResponse;
import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.config.RabbitMQConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(classes = Application.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class ProcessingChainIT {
    private static final Network NETWORK = Network.newNetwork();
    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("processing").withUsername("smp").withPassword("smp")
            .withNetwork(NETWORK).withNetworkAliases("postgres");
    @Container
    @ServiceConnection
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-alpine")
            .withEnv("RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS", "+S 2:2")
            .withNetwork(NETWORK).withNetworkAliases("rabbitmq");
    @Container
    static final GenericContainer<?> WIREMOCK = new GenericContainer<>("wiremock/wiremock:3.13.1")
            .withEnv("JAVA_TOOL_OPTIONS", "-Xmx128m -XX:ActiveProcessorCount=2")
            .withNetwork(NETWORK).withNetworkAliases("wiremock").withExposedPorts(8080)
            .waitingFor(Wait.forHttp("/__admin/mappings").forStatusCode(200));
    @Container
    static final GenericContainer<?> CARDS = application("card-management", "cards")
            .withEnv("METRICS_SCHEDULER_ENABLED", "false").dependsOn(POSTGRES, RABBIT);
    @Container
    static final GenericContainer<?> AUTHORIZATION = application("authorization", "authorization")
            .withEnv("CARD_MGMT_URL", "http://cards:8080")
            .withEnv("BIN_LOOKUP_URL", "http://wiremock:8080").dependsOn(CARDS, WIREMOCK);
    @Container
    static final GenericContainer<?> LOGGER = application("transaction-logger", "logger")
            .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true").dependsOn(POSTGRES, RABBIT);

    @Autowired private TestRestTemplate http;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;
    @Autowired private RabbitTemplate rabbit;
    @Autowired private AmqpAdmin amqp;
    private String observationQueue;

    @DynamicPropertySource
    static void serviceAddresses(DynamicPropertyRegistry properties) {
        properties.add("switch.authorization-url", () -> address(AUTHORIZATION));
        properties.add("switch.logger-url", () -> address(LOGGER));
        properties.add("switch.merchant-acquirer-url", () -> address(WIREMOCK));
    }

    @BeforeEach
    void clearState() {
        transactions.executeWithoutResult(status -> jdbc.execute(
                "TRUNCATE cards, reservations, reservation_rollbacks, outbox_event, limit_usage, transactions "
                        + "RESTART IDENTITY CASCADE"));
        amqp.purgeQueue(RabbitMQConfig.QUEUE, false);
        amqp.purgeQueue(RabbitMQConfig.DLQ_QUEUE, false);
        observationQueue = "practice6-observe-" + UUID.randomUUID();
        amqp.declareQueue(new Queue(observationQueue, false, false, true));
        amqp.declareBinding(new Binding(observationQueue, Binding.DestinationType.QUEUE,
                RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, null));
        amqp.purgeQueue(observationQueue, false);
        assertThat(http.postForEntity(address(WIREMOCK) + "/__admin/reset", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        stub(Map.of("method", "GET", "url", "/api/bin/400000"),
                Map.of("bin", "400000", "issuerId", "ISS001", "issuerName", "TEST BANK"));
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(Objects.requireNonNull(amqp.getQueueInfo(RabbitMQConfig.QUEUE)).getConsumerCount())
                        .isGreaterThan(0));
    }

    @AfterEach
    void removeObservationQueue() {
        if (observationQueue != null) {
            amqp.deleteQueue(observationQueue);
        }
    }

    @Test
    void shouldApproveAndLeaveMatchingDatabaseAndBrokerTraces() {
        // Arrange: подготовка через CMS коммитится до вызова Switch.
        ResponseEntity<JsonNode> card = http.postForEntity(address(CARDS) + "/api/cards",
                Map.of("bin", "400000", "cardholderName", "IVAN IVANOV", "currencyCode", "643",
                        "dailyLimit", 500, "monthlyLimit", 2000, "initialBalance", 1000), JsonNode.class);
        assertThat(card.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String pan = Objects.requireNonNull(card.getBody()).path("pan").asText();
        AuthorizationRequest request = request(pan);
        Map<String, Object> feeRequest = Map.of("method", "POST", "url", "/api/simulator/merchant/fee",
                "bodyPatterns", List.of(Map.of("matchesJsonPath", Map.of("expression", "$.pan", "equalTo", pan)),
                        Map.of("matchesJsonPath", Map.of("expression", "$.stan", "equalTo", request.stan()))));
        stub(feeRequest, Map.of("acquirerFee", 5));

        // Act: фактический вход Switch — /route, /authorize принадлежит Authorization.
        ResponseEntity<AuthorizationResponse> response = http.postForEntity(
                "/api/internal/route", request, AuthorizationResponse.class);

        // Assert: ответ, сообщение и три участка финансового состояния.
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        AuthorizationResponse approved = Objects.requireNonNull(response.getBody());
        assertThat(approved.status()).isEqualTo("APPROVED");
        assertThat(approved.responseCode()).isEqualTo("00");
        assertThat(approved.rrn()).matches("\\d{12}");
        Message observed = receive(observationQueue);
        assertThat(observed.getMessageProperties().getReceivedExchange()).isEqualTo(RabbitMQConfig.EXCHANGE);
        assertThat(observed.getMessageProperties().getReceivedRoutingKey()).isEqualTo(RabbitMQConfig.ROUTING_KEY);
        TransactionRequest event = (TransactionRequest) rabbit.getMessageConverter().fromMessage(observed);
        assertThat(event.pan()).isEqualTo(pan);
        assertThat(event.stan()).isEqualTo(request.stan());
        assertThat(event.rrn()).isEqualTo(approved.rrn());
        assertThat(event.status()).isEqualTo(TransactionStatus.APPROVED);
        assertThat(event.amount()).isEqualByComparingTo("100");
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                transactions.executeWithoutResult(status -> assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM transactions WHERE rrn = ? AND stan = ? AND pan = ?",
                        Long.class, approved.rrn(), request.stan(), pan)).isEqualTo(1)));
        transactions.executeWithoutResult(status -> {
            assertThat(jdbc.queryForObject("SELECT available_balance FROM cards WHERE pan = ?",
                    BigDecimal.class, pan)).isEqualByComparingTo("900");
            assertThat(jdbc.queryForObject("SELECT reservation_amount FROM reservations WHERE pan = ? AND rrn = ? "
                            + "AND status = 'RESERVED'", BigDecimal.class, pan, approved.rrn())).isEqualByComparingTo("100");
            assertThat(jdbc.queryForObject("SELECT daily_amount FROM limit_usage WHERE pan = ? AND usage_date = ?",
                    BigDecimal.class, pan, request.transmissionDateTime().atZone(ZoneOffset.UTC).toLocalDate()))
                    .isEqualByComparingTo("100");
            assertThat(jdbc.queryForObject("SELECT monthly_amount FROM limit_usage WHERE pan = ?",
                    BigDecimal.class, pan)).isEqualByComparingTo("100");
            assertThat(jdbc.queryForObject("SELECT acquiring_fee FROM transactions WHERE rrn = ?",
                    BigDecimal.class, approved.rrn())).isEqualByComparingTo("5");
        });
        assertRequests(Map.of("method", "GET", "url", "/api/bin/400000"), 1);
        assertRequests(feeRequest, 1);
    }

    @Test
    void shouldDeadLetterMalformedJsonAndContinueWithValidMessage() {
        // Arrange: DLX, DLQ и TTL 60 секунд объявляет настоящая конфигурация Switch.
        byte[] brokenJson = "{\"stan\":".getBytes(UTF_8);
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setMessageId(UUID.randomUUID().toString());
        TransactionRequest valid = transaction();

        // Act
        rabbit.send(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, new Message(brokenJson, properties));

        // Assert: извлекаем DLQ-сообщение однократно, до истечения TTL.
        Message rejected = receive(RabbitMQConfig.DLQ_QUEUE);
        assertThat(rejected.getBody()).isEqualTo(brokenJson);
        List<Map<String, ?>> deaths = rejected.getMessageProperties().getXDeathHeader();
        assertThat(deaths).hasSize(1);
        assertThat(deaths.getFirst().get("queue")).isEqualTo(RabbitMQConfig.QUEUE);
        assertThat(deaths.getFirst().get("reason")).isEqualTo("rejected");
        assertThat(deaths.getFirst().get("count")).isEqualTo(1L);
        assertThat(Objects.requireNonNull(amqp.getQueueInfo(RabbitMQConfig.QUEUE)).getMessageCount()).isZero();
        assertThat(http.getForEntity(address(LOGGER) + "/health", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        rabbit.convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, valid);
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                transactions.executeWithoutResult(status -> {
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM transactions", Long.class)).isEqualTo(1);
                    assertThat(jdbc.queryForObject("SELECT rrn FROM transactions WHERE id = ?", String.class, valid.id()))
                            .isEqualTo(valid.rrn());
                    assertThat(jdbc.queryForObject("SELECT pan FROM transactions WHERE id = ?", String.class, valid.id()))
                            .isEqualTo(valid.pan());
                }));
    }

    private Message receive(String queue) {
        return await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100))
                .until(() -> rabbit.receive(queue), Objects::nonNull);
    }

    private void stub(Map<String, Object> request, Map<String, Object> body) {
        ResponseEntity<JsonNode> result = http.postForEntity(address(WIREMOCK) + "/__admin/mappings",
                Map.of("request", request, "response", Map.of("status", 200,
                        "headers", Map.of("Content-Type", "application/json"), "jsonBody", body)), JsonNode.class);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    private void assertRequests(Map<String, Object> request, int expected) {
        ResponseEntity<JsonNode> result = http.postForEntity(address(WIREMOCK) + "/__admin/requests/count",
                request, JsonNode.class);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(Objects.requireNonNull(result.getBody()).path("count").asInt()).isEqualTo(expected);
    }

    private static AuthorizationRequest request(String pan) {
        return new AuthorizationRequest("0100", digits(6), pan, "000000", new BigDecimal("100"), "643",
                Instant.now().truncatedTo(ChronoUnit.MILLIS), "TERM0001", "POS", "MERCH0000000001", "5411", "ACQ001", "ISS001");
    }

    private static TransactionRequest transaction() {
        AuthorizationRequest request = request("400000" + digits(10));
        return new TransactionRequest(UUID.randomUUID(), request.mti(), request.stan(), digits(12), request.pan(),
                request.processingCode(), request.amount(), request.currencyCode(), request.terminalId(),
                request.terminalType(), request.merchantId(), request.mcc(), request.acquirerId(), request.issuerId(),
                BigDecimal.ZERO, TransactionStatus.APPROVED, null, "ABC123", 1,
                request.transmissionDateTime(), request.transmissionDateTime());
    }

    private static String digits(int length) {
        long bound = BigDecimal.TEN.pow(length).longValueExact();
        return String.format("%0" + length + "d", Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), bound));
    }

    private static GenericContainer<?> application(String module, String alias) {
        Path jar = Path.of(System.getProperty("integration.servicesDir"), module, "target", module + "-1.0.0.jar")
                .toAbsolutePath().normalize();
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException("Build the integration-tests Maven profile first: missing " + jar);
        }
        return new GenericContainer<>("eclipse-temurin:21-jre-jammy")
                .withCopyFileToContainer(MountableFile.forHostPath(jar), "/app.jar")
                .withCommand("java", "-jar", "/app.jar")
                .withNetwork(NETWORK).withNetworkAliases(alias).withExposedPorts(8080)
                .withEnv("SERVER_PORT", "8080").withEnv("PORT", "8080")
                .withEnv("JAVA_TOOL_OPTIONS", "-Xmx192m -XX:ActiveProcessorCount=2")
                .withEnv("POSTGRES_HOST", "postgres").withEnv("POSTGRES_PORT", "5432")
                .withEnv("POSTGRES_DB", POSTGRES.getDatabaseName())
                .withEnv("POSTGRES_USER", POSTGRES.getUsername()).withEnv("POSTGRES_PASSWORD", POSTGRES.getPassword())
                .withEnv("SPRING_RABBITMQ_HOST", "rabbitmq")
                .withEnv("SPRING_RABBITMQ_USERNAME", RABBIT.getAdminUsername())
                .withEnv("SPRING_RABBITMQ_PASSWORD", RABBIT.getAdminPassword())
                .waitingFor(Wait.forHttp("/health").forStatusCode(200)).withStartupTimeout(Duration.ofSeconds(60));
    }

    private static String address(GenericContainer<?> container) {
        return "http://" + container.getHost() + ":" + container.getMappedPort(8080);
    }
}
