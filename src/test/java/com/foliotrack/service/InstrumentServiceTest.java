package com.foliotrack.service;

import com.foliotrack.domain.Instrument;
import com.foliotrack.dto.InstrumentResponse;
import com.foliotrack.exception.NotFoundException;
import com.foliotrack.repository.InstrumentRepository;
import com.foliotrack.repository.PortfolioSnapshotRepository;
import com.foliotrack.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

@ExtendWith(MockitoExtension.class)
class InstrumentServiceTest {

    @Mock
    private InstrumentRepository instrumentRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private PortfolioSnapshotRepository snapshotRepository;

    @InjectMocks
    private InstrumentService instrumentService;

    @Test
    void listInstrumentsMapsEntitiesToResponses() {
        when(instrumentRepository.findAllByOrderBySymbolAsc()).thenReturn(List.of(
                new Instrument("AAPL", "Apple Inc.", new BigDecimal("227.50")),
                new Instrument("MSFT", "Microsoft Corporation", new BigDecimal("415.30"))));

        List<InstrumentResponse> instruments = instrumentService.listInstruments();

        assertThat(instruments).extracting(InstrumentResponse::symbol).containsExactly("AAPL", "MSFT");
        assertThat(instruments.get(0).name()).isEqualTo("Apple Inc.");
        assertThat(instruments.get(0).currentPrice()).isEqualTo("227.50");
    }

    @Test
    void updatePriceChangesEntityAndReturnsResponse() {
        Instrument aapl = new Instrument("AAPL", "Apple Inc.", new BigDecimal("227.50"));
        when(instrumentRepository.findBySymbolForPriceChange("AAPL")).thenReturn(Optional.of(aapl));
        Instant beforeUpdate = Instant.now();

        InstrumentResponse response = instrumentService.updatePrice("AAPL", new BigDecimal("250.00"));

        // The managed entity is modified; JPA dirty checking writes it on commit, so no save() is needed
        assertThat(aapl.getCurrentPrice()).isEqualTo("250.00");
        assertThat(response.symbol()).isEqualTo("AAPL");
        assertThat(response.currentPrice()).isEqualTo("250.00");
        // The response must carry the new timestamp, not the one from before the update
        assertThat(response.updatedAt()).isAfterOrEqualTo(beforeUpdate);
    }

    @Test
    void updatePriceNormalisesSymbolToUpperCase() {
        Instrument aapl = new Instrument("AAPL", "Apple Inc.", new BigDecimal("227.50"));
        when(instrumentRepository.findBySymbolForPriceChange("AAPL")).thenReturn(Optional.of(aapl));

        InstrumentResponse response = instrumentService.updatePrice("aapl", new BigDecimal("230.00"));

        assertThat(response.currentPrice()).isEqualTo("230.00");
    }

    @Test
    void priceChangeLocksTheInstrumentThenItsHoldersThenSnapshotsThem() {
        Instrument aapl = aaplWithId(5L);
        when(instrumentRepository.findBySymbolForPriceChange("AAPL")).thenReturn(Optional.of(aapl));
        when(userRepository.lockUsersHoldingInstrument(5L)).thenReturn(List.of(2L, 7L));

        instrumentService.updatePrice("AAPL", new BigDecimal("250.00"));

        // Instrument first, then the holders (in id order, by the query), the same order an order takes its locks,
        // so a price change and an order can't deadlock. The snapshot is written after the new price.
        InOrder order = inOrder(instrumentRepository, userRepository, snapshotRepository);
        order.verify(instrumentRepository).findBySymbolForPriceChange("AAPL");
        order.verify(userRepository).lockUsersHoldingInstrument(5L);
        order.verify(snapshotRepository).recordFor(List.of(2L, 7L));
        assertThat(aapl.getCurrentPrice()).isEqualTo("250.00");
    }

    @Test
    void priceChangeWithNoHoldersRecordsNoSnapshot() {
        Instrument aapl = aaplWithId(5L);
        when(instrumentRepository.findBySymbolForPriceChange("AAPL")).thenReturn(Optional.of(aapl));
        when(userRepository.lockUsersHoldingInstrument(5L)).thenReturn(List.of());

        instrumentService.updatePrice("AAPL", new BigDecimal("250.00"));

        verify(snapshotRepository, never()).recordFor(anyList());
        assertThat(aapl.getCurrentPrice()).isEqualTo("250.00");
    }

    @Test
    void unchangedPriceChangesNothingAndRecordsNoSnapshot() {
        Instrument aapl = aaplWithId(5L);
        Instant updatedAt = aapl.getUpdatedAt();
        when(instrumentRepository.findBySymbolForPriceChange("AAPL")).thenReturn(Optional.of(aapl));

        // 227.5 and 227.50 are the same price: compared by value, not by scale
        InstrumentResponse response = instrumentService.updatePrice("AAPL", new BigDecimal("227.5"));

        assertThat(response.currentPrice()).isEqualTo("227.50");
        assertThat(aapl.getUpdatedAt()).isEqualTo(updatedAt);
        verifyNoInteractions(userRepository, snapshotRepository);
    }

    @Test
    void updatePriceForUnknownSymbolThrowsNotFound() {
        when(instrumentRepository.findBySymbolForPriceChange("ZZZZ")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> instrumentService.updatePrice("ZZZZ", new BigDecimal("1.00")))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("ZZZZ");
        verifyNoInteractions(userRepository, snapshotRepository);
    }

    private static Instrument aaplWithId(long id) {
        Instrument aapl = new Instrument("AAPL", "Apple Inc.", new BigDecimal("227.50"));
        setField(aapl, "id", id);
        return aapl;
    }
}
