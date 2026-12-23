package com.foliotrack.repository;

import com.foliotrack.domain.Role;
import com.foliotrack.domain.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

// Spring Data generates the implementation at startup; JpaRepository already provides findById, save, etc.
public interface UserRepository extends JpaRepository<User, Long> {

    // PESSIMISTIC_WRITE makes Hibernate add a row lock (FOR UPDATE / FOR NO KEY UPDATE on Postgres) to the SELECT.
    // A second transaction asking for the same user blocks here until the first commits or rolls back,
    // so concurrent orders for one user run strictly one after another.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.id = :id")
    Optional<User> findByIdForUpdate(Long id);

    // A price change locks every user that holds the instrument before writing their snapshots, so no order for them
    // can commit in between (the snapshot would otherwise mix the new price with stale holdings). ORDER BY id: rows
    // are locked in id order, the same in every transaction, so two price changes with overlapping holders can't
    // each hold one user while waiting for the other's. Called with the instrument already locked, so the set of
    // holders can't change while this runs. Returns the locked user ids.
    @Query(nativeQuery = true, value = """
            SELECT u.id FROM users u
            WHERE u.id IN (SELECT h.user_id FROM holdings h WHERE h.instrument_id = :instrumentId)
            ORDER BY u.id
            FOR UPDATE
            """)
    List<Long> lockUsersHoldingInstrument(Long instrumentId);

    // Written out instead of derived (findByEmailIgnoreCase), because the derived query compares upper(email),
    // which can't use V4's unique index on lower(email). Callers pass the email already lower-cased.
    @Query("SELECT u FROM User u WHERE lower(u.email) = :email")
    Optional<User> findByNormalizedEmail(String email);

    @Query("SELECT count(u) > 0 FROM User u WHERE lower(u.email) = :email")
    boolean existsByNormalizedEmail(String email);

    // Runs on EVERY authenticated request (see TokenStateAuthenticationConverter), so it selects two columns by
    // primary key rather than loading the whole entity
    @Query("SELECT new com.foliotrack.repository.UserTokenState(u.tokenVersion, u.role) FROM User u WHERE u.id = :id")
    Optional<UserTokenState> findTokenStateById(Long id);

    // One atomic UPDATE in the database (no read-modify-write in Java), so two logouts at once can't lose an
    // increment. Returns the number of rows changed: 0 if the account no longer exists.
    @Modifying
    @Query("UPDATE User u SET u.tokenVersion = u.tokenVersion + 1 WHERE u.id = :id")
    int incrementTokenVersion(Long id);

    // Startup check only (AdminBootstrap): the admins, to look for a placeholder password among them
    List<User> findByRole(Role role);
}
