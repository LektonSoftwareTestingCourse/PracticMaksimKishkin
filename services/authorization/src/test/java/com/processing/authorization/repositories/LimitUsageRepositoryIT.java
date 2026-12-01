package com.processing.authorization.repositories;

import com.processing.authorization.entities.LimitUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LimitUsageRepositoryIT {

    private static final String PAN = "4000001234560001";
    private static final BigDecimal DAILY_LIMIT = new BigDecimal("10000.00");
    private static final BigDecimal MONTHLY_LIMIT = new BigDecimal("100000.00");

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private LimitUsageRepository repository;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private LocalDate usageDate;

    @BeforeEach
    void cleanUp() {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.execute("TRUNCATE TABLE limit_usage RESTART IDENTITY CASCADE");
        usageDate = LocalDate.now();
    }

    @Test
    void shouldCreateRowOnFirstUpsert() {
        // Arrange + Act
        int updated = upsert(new BigDecimal("1000.00"));

        // Assert
        assertThat(updated).isEqualTo(1);
        List<LimitUsage> rows = repository.findAll();
        assertThat(rows).hasSize(1);
        LimitUsage row = rows.getFirst();
        assertThat(row.getPan()).isEqualTo(PAN);
        assertThat(row.getUsageDate()).isEqualTo(usageDate);
        assertThat(row.getDailyAmount()).isEqualByComparingTo("1000.00");
        assertThat(row.getMonthlyAmount()).isEqualByComparingTo("1000.00");
    }

    @Test
    void shouldAccumulateAmountsOnRepeatedUpsertWithoutDuplicates() {
        // Arrange
        assertThat(upsert(new BigDecimal("1000.00"))).isEqualTo(1);

        // Act: повторный upsert по той же паре (pan, usage_date)
        int updated = upsert(new BigDecimal("500.00"));

        // Assert
        assertThat(updated).isEqualTo(1);
        List<LimitUsage> rows = repository.findAll();
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().getDailyAmount()).isEqualByComparingTo("1500.00");
        assertThat(rows.getFirst().getMonthlyAmount()).isEqualByComparingTo("1500.00");
    }

    @Test
    void shouldRejectUpsertThatExceedsDailyLimitAndKeepStateUnchanged() {
        // Arrange
        assertThat(upsert(new BigDecimal("8000.00"))).isEqualTo(1);

        // Act
        int updated = upsert(new BigDecimal("3000.00"));

        // Assert
        assertThat(updated).isZero();
        List<LimitUsage> rows = repository.findAll();
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().getDailyAmount()).isEqualByComparingTo("8000.00");
        assertThat(rows.getFirst().getMonthlyAmount()).isEqualByComparingTo("8000.00");
    }

    private int upsert(BigDecimal amount) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        Integer result = template.execute(status ->
                repository.upsertLimitUsage(PAN, usageDate, amount, DAILY_LIMIT, MONTHLY_LIMIT));
        return result != null ? result : 0;
    }
}
