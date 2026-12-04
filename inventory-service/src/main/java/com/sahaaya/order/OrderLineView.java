package com.sahaaya.order;

import java.io.Serializable;
import java.util.UUID;
import jakarta.persistence.*;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Table(name = "order_line")
class OrderLineView {
    @Embeddable
    record Key(@Column(name = "order_id") UUID orderId, @Column(name = "sku_id") long skuId,
            @Column(name = "node_id") long nodeId) implements Serializable {}
    @EmbeddedId private Key id;
    private int quantity;
    private long unitPriceMinorUnits;

    OrderDetails.Line details() {
        return new OrderDetails.Line(id.skuId(), id.nodeId(), quantity, unitPriceMinorUnits);
    }
}
