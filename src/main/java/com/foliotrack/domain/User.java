package com.foliotrack.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.CreationTimestamp;

import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "users")
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(nullable = false, unique = true)
    private String email;

    @Column(name = "cash_balance", nullable = false, precision = 15, scale = 2)
    private BigDecimal cashBalance;

    // BCrypt hash, never the password itself. NULL for the seeded demo users, who therefore can't log in.
    @Column(name = "password_hash", length = 100)
    private String passwordHash;

    // STRING, not ORDINAL: reordering the enum must never silently change who is an admin
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private Role role = Role.USER;

    // Copied into every access token and compared on each request; logout increments it (V5). Only written by
    // UserRepository.incrementTokenVersion, so no setter.
    @Column(name = "token_version", nullable = false)
    private int tokenVersion;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    // JPA instantiates entities reflectively and needs a no-arg constructor
    protected User() {
    }

    public User(String name, String email, BigDecimal cashBalance) {
        this.name = name;
        this.email = email;
        this.cashBalance = cashBalance;
    }

    // For accounts that can log in: registered users and the bootstrapped admin
    public User(String name, String email, BigDecimal cashBalance, String passwordHash, Role role) {
        this(name, email, cashBalance);
        this.passwordHash = passwordHash;
        this.role = role;
    }

    // The service checks affordability first; the DB's CHECK (cash_balance >= 0) is the last line of defence
    public void debit(BigDecimal amount) {
        this.cashBalance = cashBalance.subtract(amount);
    }

    public void credit(BigDecimal amount) {
        this.cashBalance = cashBalance.add(amount);
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getEmail() {
        return email;
    }

    public BigDecimal getCashBalance() {
        return cashBalance;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public Role getRole() {
        return role;
    }

    public int getTokenVersion() {
        return tokenVersion;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
