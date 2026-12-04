package com.sahaaya.checkout.saga;

import java.util.List;
import com.sahaaya.order.OrderDetails.Line;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

@Component
public class ProvisionalAllocation {
    // Phase 3 accepts the existing position-level hold and checks its immutable quotation.
    public List<Line> select(List<Line> held, long payable) {
        long total = 0;
        for (Line line : held) {
            total = Math.addExact(total, Math.multiplyExact(line.quantity(), line.unitPriceMinorUnits()));
        }
        if (total != payable) throw new DataIntegrityViolationException("Ownership differs from payment intent");
        return held;
    }

    public static class FulfilmentRejected extends RuntimeException {}
}
