package com.processing.transactionlogger.listener;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.transactionlogger.config.RabbitMQConfig;
import com.processing.transactionlogger.config.TestDlqTopologyConfig;
import com.processing.transactionlogger.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(TestDlqTopologyConfig.class)
class TransactionLogDlqIT {

    static {
        System.setProperty("spring.amqp.deserialization.trust.all", "true");
    }
    private static final AtomicInteger STAN_SEQUENCE = new AtomicInteger(100000);

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection
    static RabbitMQContainer rabbit = new RabbitMQContainer(
            DockerImageName.parse("rabbitmq:3.13-management"));

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private AmqpAdmin amqpAdmin;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void cleanUp() {
        new JdbcTemplate(dataSource).execute("TRUNCATE TABLE transactions");
        amqpAdmin.purgeQueue(RabbitMQConfig.QUEUE, false);
        amqpAdmin.purgeQueue(TestDlqTopologyConfig.DLQ_QUEUE, false);
    }

    @Test
    void shouldDeadLetterPoisonMessageAndKeepConsumerAlive() {
        // Act
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_SERIALIZED_OBJECT);
        Message poisonMessage = new Message(
                "{ this is not a valid transaction payload }".getBytes(StandardCharsets.UTF_8),
                properties);
        rabbitTemplate.send(
                RabbitMQConfig.EXCHANGE,
                RabbitMQConfig.ROUTING_KEY,
                poisonMessage);

        // Assert 1
        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                assertThat(messageCount(TestDlqTopologyConfig.DLQ_QUEUE)).isEqualTo(1));

        // Assert 2
        assertThat(messageCount(RabbitMQConfig.QUEUE)).isZero();

        // Assert 3
        TransactionRequest validRequest = validRequest();
        rabbitTemplate.convertAndSend(
                RabbitMQConfig.EXCHANGE,
                RabbitMQConfig.ROUTING_KEY,
                validRequest);
        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                assertThat(transactionRepository.findById(validRequest.id())).isPresent());
    }

    private long messageCount(String queue) {
        QueueInformation info = amqpAdmin.getQueueInfo(queue);
        return Objects.requireNonNull(info).getMessageCount();
    }

    private static TransactionRequest validRequest() {
        Instant now = Instant.now();
        return new TransactionRequest(
                UUID.randomUUID(),
                "0100",
                nextStan(),
                "123456789012",
                "4000001234567890",
                "000000",
                new BigDecimal("1000.00"),
                "643",
                "TERM0001",
                "POS",
                "MERCH0000000002",
                "5045",
                "ACQ002",
                "ISS001",
                BigDecimal.ZERO,
                TransactionStatus.APPROVED,
                null,
                "TEST01",
                5,
                now,
                now);
    }

    private static String nextStan() {
        return String.format("%06d", STAN_SEQUENCE.incrementAndGet() % 1_000_000);
    }
}
