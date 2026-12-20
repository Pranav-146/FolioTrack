package com.foliotrack.repository;

import com.foliotrack.domain.Instrument;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface InstrumentRepository extends JpaRepository<Instrument, Long> {

    // Derived query: Spring Data builds the SQL from the method name
    Optional<Instrument> findBySymbol(String symbol);

    // Orders: FOR SHARE on the instrument row (PESSIMISTIC_READ on PostgreSQL). Orders from different users share it,
    // so they still run in parallel; a price change (below) waits for them, and they wait for it. That keeps the price
    // fixed for the whole order and keeps the set of holders fixed for the whole price change.
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT i FROM Instrument i WHERE i.symbol = :symbol")
    Optional<Instrument> findBySymbolForShare(String symbol);

    // Price changes: FOR NO KEY UPDATE, written out rather than left to the lock mode, because it is the weakest lock
    // that conflicts with FOR SHARE. FOR UPDATE would also block the foreign-key checks (KEY SHARE) of inserts that
    // merely reference the instrument, which serializes more than needed. Two price changes of one instrument still
    // queue on it. See README "Lock order" for why this order of locks can't deadlock.
    @Query(nativeQuery = true, value = "SELECT * FROM instruments WHERE symbol = :symbol FOR NO KEY UPDATE")
    Optional<Instrument> findBySymbolForPriceChange(String symbol);

    List<Instrument> findAllByOrderBySymbolAsc();
}
