package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapperImpl;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CardRepositoryPersistenceAdapter.class, CardPersistenceMapperImpl.class, CardExpiryDateMapper.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class CardRepositoryIT {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired private CardRepository repository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    private TransactionTemplate transactions;

    @BeforeEach
    void clearDatabase() {
        transactions = new TransactionTemplate(transactionManager);
        transactions.executeWithoutResult(status -> jdbc.execute(
                "TRUNCATE cards, reservations, reservation_rollbacks, outbox_event RESTART IDENTITY CASCADE"));
    }

    @Test
    void shouldCreateAndFindCardWithoutChangingFields() {
        // Arrange: проверка исходного состояния выполняется в отдельной транзакции.
        Card expected = card(uniquePan(), CardStatus.ACTIVE);
        transactions.executeWithoutResult(status -> assertThat(repository.findByPan(expected.pan())).isEmpty());

        // Act: сохранение коммитится до чтения.
        Card saved = transactions.execute(status -> repository.create(expected));

        // Assert: новый persistence context не может вернуть объект из кэша первой транзакции.
        transactions.executeWithoutResult(status -> {
            assertThat(saved).isEqualTo(expected);
            assertThat(repository.findByPan(expected.pan())).contains(expected);
        });
    }

    @Test
    void shouldRejectDuplicateActivePanAndKeepOriginalCard() {
        // Arrange
        String pan = uniquePan();
        Card original = card(pan, CardStatus.ACTIVE);
        transactions.executeWithoutResult(status -> repository.create(original));
        Card duplicate = card(pan, CardStatus.ACTIVE);

        // Act / Assert: исключение приводит к rollback только второй транзакции.
        assertThatThrownBy(() -> transactions.execute(status -> repository.create(duplicate)))
                .isInstanceOf(PanCollisionException.class);

        transactions.executeWithoutResult(status -> {
            assertThat(repository.findByPan(pan)).contains(original);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM cards WHERE pan = ?", Long.class, pan)).isEqualTo(1);
        });
    }

    @Test
    void shouldReusePanOfDeletedCard() {
        // Arrange: V5.8 исключает DELETED из уникального индекса.
        String pan = uniquePan();
        Card deleted = card(pan, CardStatus.DELETED);
        transactions.executeWithoutResult(status -> repository.create(deleted));
        Card active = card(pan, CardStatus.ACTIVE);

        // Act
        Card saved = transactions.execute(status -> repository.create(active));

        // Assert: ORM скрывает DELETED, поэтому обе физические строки считаются через SQL.
        transactions.executeWithoutResult(status -> {
            assertThat(saved).isEqualTo(active);
            assertThat(repository.findByPan(pan)).contains(active);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM cards WHERE pan = ?", Long.class, pan)).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM cards WHERE pan = ? AND status = 'DELETED'",
                    Long.class, pan)).isEqualTo(1);
        });
    }

    private static String uniquePan() {
        return "400000" + String.format("%010d", Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 10000000000L));
    }

    private static Card card(String pan, CardStatus status) {
        return new Card(UUID.randomUUID(), pan, "400000", "IVAN IVANOV", YearMonth.of(2030, 12), status, "643",
                new BigDecimal("500"), new BigDecimal("2000"), new BigDecimal("1000"), "ISS001",
                Instant.parse("2026-10-01T10:15:30Z"));
    }
}
