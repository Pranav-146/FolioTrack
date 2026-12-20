package com.foliotrack.service;

import com.foliotrack.domain.Instrument;
import com.foliotrack.dto.InstrumentResponse;
import com.foliotrack.exception.NotFoundException;
import com.foliotrack.repository.InstrumentRepository;
import com.foliotrack.repository.PortfolioSnapshotRepository;
import com.foliotrack.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;

@Service
public class InstrumentService {

    private final InstrumentRepository instrumentRepository;
    private final UserRepository userRepository;
    private final PortfolioSnapshotRepository snapshotRepository;

    // Constructor injection: Spring passes in the repository beans. Dependencies are final and explicit,
    // and tests can construct the service with mocks without any Spring magic.
    public InstrumentService(InstrumentRepository instrumentRepository, UserRepository userRepository,
                             PortfolioSnapshotRepository snapshotRepository) {
        this.instrumentRepository = instrumentRepository;
        this.userRepository = userRepository;
        this.snapshotRepository = snapshotRepository;
    }

    @Transactional(readOnly = true)
    public List<InstrumentResponse> listInstruments() {
        return instrumentRepository.findAllByOrderBySymbolAsc().stream()
                .map(InstrumentResponse::from)
                .toList();
    }

    // A price change and the snapshots it causes are ONE transaction: every holder's chart moves with the price,
    // or nothing does. Locks, in the global order (instrument, then users by id; README "Lock order"):
    //   1. the instrument, FOR NO KEY UPDATE: waits for in-flight orders on it (they hold FOR SHARE) and blocks new
    //      ones, so nobody opens or closes a position in it while we work: the holders found next stay the holders;
    //   2. every holder's user row, in id order: their own orders for OTHER instruments can't commit in between,
    //      so each snapshot is a portfolio that really existed after this change.
    // An order holds at most one instrument and one user and takes them in the same order, and holders are always
    // locked by ascending id, so no two of these transactions can wait for each other in a cycle.
    // Cost: one snapshot row per holder, written by one INSERT ... SELECT, while their rows are locked; with many
    // holders that is a longer transaction, during which those users' orders wait.
    @Transactional
    public InstrumentResponse updatePrice(String symbol, BigDecimal newPrice) {
        String normalizedSymbol = symbol.toUpperCase(Locale.ROOT);
        Instrument instrument = instrumentRepository.findBySymbolForPriceChange(normalizedSymbol)
                .orElseThrow(() -> new NotFoundException("Instrument not found: " + normalizedSymbol));

        // The same price is no market movement: nothing to update and no snapshot (compareTo: 227.5 == 227.50)
        if (instrument.getCurrentPrice().compareTo(newPrice) == 0) {
            return InstrumentResponse.from(instrument);
        }

        List<Long> holderIds = userRepository.lockUsersHoldingInstrument(instrument.getId());

        // No save() call: the entity is managed inside this transaction, so Hibernate detects the
        // change (dirty checking); recordFor flushes it before computing the snapshots.
        instrument.updatePrice(newPrice);
        if (!holderIds.isEmpty()) {
            snapshotRepository.recordFor(holderIds);
        }
        return InstrumentResponse.from(instrument);
    }
}
