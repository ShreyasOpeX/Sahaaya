package com.sahaaya.reservation.persistence;

import java.io.Serializable;
import java.util.UUID;
import jakarta.persistence.*;
import org.hibernate.annotations.Immutable;
import com.sahaaya.reservation.ReservedInventoryLine;

@Entity
@Table(name = "reservation_line")
@Immutable
public class ReservationLineEntity {
    @Embeddable
    public record LineId(@Column(name = "reservation_id") UUID reservationId,
            @Column(name = "sku_id") long skuId, @Column(name = "node_id") long nodeId) implements Serializable {}

    @EmbeddedId private LineId id;
    private int quantity;

    protected ReservationLineEntity() {}

    public ReservedInventoryLine toLine() {
        return new ReservedInventoryLine(id.skuId(), id.nodeId(), quantity);
    }
}
