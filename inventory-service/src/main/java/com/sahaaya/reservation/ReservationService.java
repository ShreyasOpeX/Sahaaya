package com.sahaaya.reservation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.sahaaya.inventory.InventoryPosition;
import com.sahaaya.inventory.InventoryRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.sahaaya.reservation.ReservationException.Reason.*;

@Service
public class ReservationService {
    private static final int MAX_CART_LINES = 100;

    private final InventoryRepository inventory;
    private final ReservationRepository reservations;
    private final TransactionTemplate transaction;

    public ReservationService(InventoryRepository inventory, ReservationRepository reservations,
            PlatformTransactionManager manager) {
        this.inventory = inventory;
        this.reservations = reservations;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public ReservationResult reserve(List<RequestedCartLine> cart) {
        var requested = normalize(cart);
        return transaction.execute(status -> persistLockedPlan(prepare(requested)));
    }

    // Callers keep the same transaction open from planning through persistence.
    List<ReservedInventoryLine> prepare(Map<Long, Integer> requested) {
        var ids = requested.keySet();
        var known = new HashSet<>(inventory.knownSkuIds(ids));
        for (long skuId : ids) {
            if (!known.contains(skuId)) {
                throw new ReservationException(UNKNOWN_SKU, "Unknown SKU " + skuId);
            }
        }
        return plan(new TreeMap<>(requested), inventory.lockPositions(ids));
    }

    ReservationResult persistLockedPlan(List<ReservedInventoryLine> plan) {
        for (var line : plan) {
            if (!inventory.moveToReserved(line.skuId(), line.nodeId(), line.quantity())) {
                throw new ReservationException(INVALID_INVENTORY_STATE, "Locked inventory could not be reserved");
            }
        }
        return reservations.save(plan);
    }

    static Map<Long, Integer> normalize(List<RequestedCartLine> cart) {
        if (cart == null || cart.isEmpty() || cart.size() > MAX_CART_LINES) {
            throw new ReservationException(INVALID_CART, "A cart must contain 1 to 100 lines");
        }
        var quantities = new TreeMap<Long, Integer>();
        for (var line : cart) {
            if (line == null || line.skuId() == null || line.skuId() <= 0 || line.quantity() <= 0) {
                throw new ReservationException(INVALID_CART, "Each line requires a positive SKU ID and quantity");
            }
            try {
                quantities.merge(line.skuId(), line.quantity(), Math::addExact);
            } catch (ArithmeticException overflow) {
                throw new ReservationException(INVALID_CART, "Requested quantity exceeds the per-SKU limit");
            }
        }
        return quantities;
    }

    private List<ReservedInventoryLine> plan(Map<Long, Integer> remaining, List<InventoryPosition> positions) {
        var lines = new ArrayList<ReservedInventoryLine>();
        for (var position : positions) {
            long skuId = position.sku().id();
            int quantity = Math.min(remaining.get(skuId), position.onlineReservable());
            if (quantity > 0) {
                lines.add(new ReservedInventoryLine(skuId, position.node().id(), quantity));
                remaining.put(skuId, remaining.get(skuId) - quantity);
            }
        }
        for (var demand : remaining.entrySet()) {
            if (demand.getValue() > 0) {
                throw new ReservationException(INSUFFICIENT_STOCK, "Insufficient stock for SKU " + demand.getKey());
            }
        }
        return lines;
    }
}
