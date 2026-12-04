package com.sahaaya.reservation.persistence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import jakarta.persistence.*;
import org.hibernate.annotations.Formula;
import org.hibernate.annotations.Immutable;

@Entity
@Table(name = "reservation")
@Immutable
public class ReservationEntity {
    @Id private UUID id;
    private String status;
    private Instant createdAt;
    private Instant expiresAt;
    private Instant expiredAt;

    @Formula("status = 'HELD' and expires_at > statement_timestamp()")
    private boolean checkoutEligible;

    @OneToMany(fetch = FetchType.LAZY)
    @JoinColumn(name = "reservation_id", insertable = false, updatable = false)
    @OrderBy("id.skuId, id.nodeId")
    private List<ReservationLineEntity> lines;

    protected ReservationEntity() {}

    public UUID id() { return id; }
    public String status() { return status; }
    public Instant createdAt() { return createdAt; }
    public Instant expiresAt() { return expiresAt; }
    public Instant expiredAt() { return expiredAt; }
    public boolean checkoutEligible() { return checkoutEligible; }
    public List<ReservationLineEntity> lines() { return List.copyOf(lines); }
}
