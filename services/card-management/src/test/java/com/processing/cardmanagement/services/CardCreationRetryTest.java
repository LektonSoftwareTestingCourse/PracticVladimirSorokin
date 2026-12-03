package com.processing.cardmanagement.services;

import com.processing.cardmanagement.events.CardEventNotifier;
import com.processing.cardmanagement.events.CardServiceCreationEvent;
import com.processing.cardmanagement.exceptions.OutOfRetriesException;
import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.options.CardServiceDefaults;
import com.processing.cardmanagement.options.CardServiceSettings;
import com.processing.cardmanagement.repositories.CardRepository;
import com.processing.cardmanagement.repositories.ReservationRepository;
import com.processing.cardmanagement.repositories.ReservationRollbackRepository;
import com.processing.cardmanagement.services.retries.RetryServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CardCreationRetryTest {
    private static final String BIN = "400000";
    private static final String PAN = "4000001234567890";
    private static final String NEXT_PAN = "4000001234567908";
    @Mock private CardRepository cards;
    @Mock private CardServiceSettings settings;
    @Mock private PanGenerator pans;
    @Mock private BinIssuerService issuers;
    @Mock private CardEventNotifier events;
    private CardServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new CardServiceImpl(cards, mock(ReservationRepository.class),
                mock(ReservationRollbackRepository.class), settings, mock(CardServiceDefaults.class),
                pans, events, issuers, new RetryServiceImpl(), mock(TransactionRunner.class));
        when(issuers.getIssuerId(BIN)).thenReturn("ISS001");
        when(settings.cardValidityPeriod()).thenReturn(3);
    }

    @Test
    void shouldRegeneratePanAfterCollision() {
        // Arrange: первая запись конфликтует с существующей картой.
        when(settings.maxCardCreationRetries()).thenReturn(1);
        when(pans.generatePan(BIN)).thenReturn(PAN, NEXT_PAN);
        when(cards.create(any(Card.class))).thenThrow(new PanCollisionException(PAN))
                .thenAnswer(invocation -> invocation.getArgument(0));

        // Act
        Card created = createCard();

        // Assert: повтор проходит с другим PAN, событие создания отправляется один раз.
        assertThat(created.pan()).isEqualTo(NEXT_PAN);
        assertThat(created.issuerId()).isEqualTo("ISS001");
        ArgumentCaptor<Card> drafts = ArgumentCaptor.forClass(Card.class);
        verify(cards, times(2)).create(drafts.capture());
        assertThat(drafts.getAllValues()).extracting(Card::pan).containsExactly(PAN, NEXT_PAN);
        verify(events).notifyListeners(isA(CardServiceCreationEvent.class));
    }

    @ParameterizedTest
    @CsvSource({"0,1", "2,3"})
    void shouldStopAfterRetryLimit(int retries, int attempts) {
        // Arrange: все попытки сохранения завершаются коллизией.
        PanCollisionException collision = new PanCollisionException(PAN);
        when(settings.maxCardCreationRetries()).thenReturn(retries);
        when(pans.generatePan(BIN)).thenReturn(PAN);
        when(cards.create(any(Card.class))).thenThrow(collision);

        // Act / Assert
        assertThatThrownBy(this::createCard).isInstanceOfSatisfying(OutOfRetriesException.class,
                error -> assertThat(error.getReason()).isSameAs(collision));
        verify(cards, times(attempts)).create(any(Card.class));
        verify(events, never()).notifyListeners(any());
    }

    private Card createCard() {
        return service.createCard(BIN, "IVAN IVANOV", "643", new BigDecimal("500"),
                new BigDecimal("2000"), new BigDecimal("1000"));
    }
}
