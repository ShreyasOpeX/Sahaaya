package com.sahaaya.order;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.Immutable;
import jakarta.persistence.*;

@Entity
@Immutable
@Table(name = "order_summary")
public class OrderView {
    @Id private UUID id;
    private UUID reservationId;
    private String status;
    private String paymentStatus;
    private long totalAmountMinorUnits;
    private String currency;
    private BigDecimal latitude;
    private BigDecimal longitude;

    @OneToMany(fetch = FetchType.LAZY)
    @JoinColumn(name = "order_id", insertable = false, updatable = false)
    @OrderBy("id.skuId, id.nodeId")
    private List<OrderLineView> lines;

    public OrderDetails details() {
        return new OrderDetails(id, reservationId, status, paymentStatus, totalAmountMinorUnits, currency,
                new OrderDetails.Destination(latitude, longitude), lines.stream().map(OrderLineView::details).toList());
    }
}
