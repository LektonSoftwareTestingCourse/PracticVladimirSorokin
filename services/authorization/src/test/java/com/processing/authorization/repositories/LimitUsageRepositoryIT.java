package com.processing.authorization.repositories;

import com.processing.authorization.entities.LimitUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false, properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class LimitUsageRepositoryIT {
    private static final LocalDate DATE = LocalDate.of(2030, 1, 15);
    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired private LimitUsageRepository repository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    private TransactionTemplate transactions;

    @BeforeEach
    void clearDatabase() {
        transactions = new TransactionTemplate(transactionManager);
        transactions.executeWithoutResult(status -> jdbc.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE"));
    }

    @Test
    void shouldCreateUsageOnFirstUpsert() {
        // Arrange
        String pan = uniquePan();
        transactions.executeWithoutResult(status -> assertThat(repository.count()).isZero());

        // Act
        Integer changed = transactions.execute(status -> upsert(pan, DATE, 100, 500, 2000));

        // Assert: чтение entity также проверяет совместимость ORM с результатом нативного SQL.
        transactions.executeWithoutResult(status -> {
            assertThat(changed).isEqualTo(1);
            List<LimitUsage> rows = repository.findAll();
            assertThat(rows).hasSize(1);
            assertThat(rows.getFirst().getPan()).isEqualTo(pan);
            assertThat(rows.getFirst().getUsageDate()).isEqualTo(DATE);
            assertThat(rows.getFirst().getDailyAmount()).isEqualByComparingTo("100");
            assertThat(rows.getFirst().getMonthlyAmount()).isEqualByComparingTo("100");
        });
    }

    @Test
    void shouldAccumulateAmountsWithoutDuplicateRow() {
        // Arrange
        String pan = uniquePan();
        transactions.executeWithoutResult(status -> assertThat(upsert(pan, DATE, 200, 500, 2000)).isEqualTo(1));

        // Act
        Integer changed = transactions.execute(status -> upsert(pan, DATE, 100, 500, 2000));

        // Assert
        transactions.executeWithoutResult(status -> {
            assertThat(changed).isEqualTo(1);
            assertUsage(pan, 1, 300);
        });
    }

    @ParameterizedTest
    @CsvSource({"99,1,499", "100,1,500", "101,0,400"})
    void shouldApplyDailyLimitAtBoundary(int amount, int expectedChanged, int total) {
        // Arrange
        String pan = uniquePan();
        transactions.executeWithoutResult(status -> assertThat(upsert(pan, DATE, 400, 500, 2000)).isEqualTo(1));

        // Act
        Integer changed = transactions.execute(status -> upsert(pan, DATE, amount, 500, 2000));

        // Assert: при превышении прежняя сумма 400 сохраняется.
        transactions.executeWithoutResult(status -> {
            assertThat(changed).isEqualTo(expectedChanged);
            assertUsage(pan, 1, total);
        });
    }

    @ParameterizedTest
    @CsvSource({"99,1,2,499", "100,1,2,500", "101,0,1,400"})
    void shouldCarryMonthlyUsageToAnotherDay(int amount, int expectedChanged, int rows, int total) {
        // Arrange
        String pan = uniquePan();
        transactions.executeWithoutResult(status -> assertThat(upsert(pan, DATE, 400, 500, 500)).isEqualTo(1));

        // Act: дневной лимит нового дня свободен, ограничивает именно сумма месяца.
        Integer changed = transactions.execute(status -> upsert(pan, DATE.plusDays(1), amount, 500, 500));

        // Assert
        transactions.executeWithoutResult(status -> {
            assertThat(changed).isEqualTo(expectedChanged);
            assertUsage(pan, rows, total);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM limit_usage WHERE pan = ? AND usage_date = ?",
                    Long.class, pan, DATE.plusDays(1))).isEqualTo(expectedChanged);
        });
    }

    @ParameterizedTest
    @CsvSource({"501,500,2000", "101,500,100"})
    void shouldRejectFirstInsertAboveLimit(int amount, int dailyLimit, int monthlyLimit) {
        // Arrange
        String pan = uniquePan();
        transactions.executeWithoutResult(status -> assertThat(repository.count()).isZero());

        // Act
        Integer changed = transactions.execute(status -> upsert(pan, DATE, amount, dailyLimit, monthlyLimit));

        // Assert
        transactions.executeWithoutResult(status -> {
            assertThat(changed).isZero();
            assertUsage(pan, 0, 0);
        });
    }

    private int upsert(String pan, LocalDate date, int amount, int dailyLimit, int monthlyLimit) {
        return repository.upsertLimitUsage(pan, date, BigDecimal.valueOf(amount),
                BigDecimal.valueOf(dailyLimit), BigDecimal.valueOf(monthlyLimit));
    }

    private void assertUsage(String pan, int rows, int total) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM limit_usage WHERE pan = ?", Long.class, pan)).isEqualTo(rows);
        assertThat(jdbc.queryForObject("SELECT coalesce(sum(daily_amount),0) FROM limit_usage WHERE pan = ?",
                BigDecimal.class, pan)).isEqualByComparingTo(BigDecimal.valueOf(total));
        assertThat(jdbc.queryForObject("SELECT coalesce(max(monthly_amount),0) FROM limit_usage WHERE pan = ?",
                BigDecimal.class, pan)).isEqualByComparingTo(BigDecimal.valueOf(total));
    }

    private static String uniquePan() {
        return "400000" + String.format("%010d", Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 10000000000L));
    }
}
