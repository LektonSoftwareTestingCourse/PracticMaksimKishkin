package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportAutoConfiguration(FlywayAutoConfiguration.class)
@Import({CardRepositoryPersistenceAdapter.class, CardExpiryDateMapper.class, MapperConfig.class})
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CardRepositoryIT {

    private static final AtomicInteger PAN_SEQUENCE = new AtomicInteger();

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private CardRepository repository;

    @Autowired
    private DataSource dataSource;

    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanUp() {
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.execute("TRUNCATE TABLE cards RESTART IDENTITY CASCADE");
    }

    @Test
    void shouldPersistAndReadCardBackWithoutDistortion() {
        // Arrange
        Card card = newCard(uniquePan(), CardStatus.ACTIVE);

        // Act
        repository.create(card);
        Optional<Card> found = repository.findByPan(card.pan());

        // Assert
        assertThat(found).isPresent();
        Card actual = found.orElseThrow();
        assertThat(actual.id()).isEqualTo(card.id());
        assertThat(actual.pan()).isEqualTo(card.pan());
        assertThat(actual.bin()).isEqualTo(card.bin());
        assertThat(actual.cardholderName()).isEqualTo(card.cardholderName());
        assertThat(actual.status()).isEqualTo(CardStatus.ACTIVE);
        assertThat(actual.currencyCode()).isEqualTo(card.currencyCode());
        assertThat(actual.expiryDate()).isEqualTo(card.expiryDate());
        assertThat(actual.dailyLimit()).isEqualByComparingTo(card.dailyLimit());
        assertThat(actual.monthlyLimit()).isEqualByComparingTo(card.monthlyLimit());
        assertThat(actual.availableBalance()).isEqualByComparingTo(card.availableBalance());
        assertThat(actual.issuerId()).isEqualTo(card.issuerId());
    }

    @Test
    void shouldRejectSecondActiveCardWithSamePan() {
        // Arrange
        String pan = uniquePan();
        repository.create(newCard(pan, CardStatus.ACTIVE));

        // Act + Assert
        assertThatThrownBy(() -> repository.create(newCard(pan, CardStatus.ACTIVE)))
                .isInstanceOf(PanCollisionException.class);
    }

    @Test
    void shouldAllowReusingPanOfDeletedCard() {
        // Arrange
        String pan = uniquePan();
        repository.create(newCard(pan, CardStatus.DELETED));

        // Act
        Card recreated = repository.create(newCard(pan, CardStatus.ACTIVE));

        // Assert
        assertThat(recreated.pan()).isEqualTo(pan);
        assertThat(repository.findByPan(pan))
                .isPresent()
                .get()
                .extracting(Card::status)
                .isEqualTo(CardStatus.ACTIVE);
    }

    @Test
    void shouldApplyPostgresSpecificPartialUniqueIndexFromMigration() {
        // Assert
        String indexDefinition = jdbcTemplate.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE indexname = 'uk_cards_pan'",
                String.class);

        assertThat(indexDefinition)
                .isNotNull()
                .containsIgnoringCase("unique")
                .containsIgnoringCase("status")
                .containsIgnoringCase("deleted");
    }

    private static Card newCard(String pan, CardStatus status) {
        return new Card(
                UUID.randomUUID(),
                pan,
                pan.substring(0, 6),
                "IVAN IVANOV",
                YearMonth.now().plusYears(3),
                status,
                "643",
                new BigDecimal("9999.99"),
                new BigDecimal("299999.99"),
                new BigDecimal("100000.00"),
                "ISS001");
    }

    private static String uniquePan() {
        int sequence = PAN_SEQUENCE.incrementAndGet();
        return String.format("400000%010d", sequence);
    }
}
