package com.sahaaya.order;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

public interface OrderReader extends Repository<OrderView, UUID> {
    @Transactional(readOnly = true)
    @Query("select o from OrderView o left join fetch o.lines where o.id = :id")
    Optional<OrderView> fetch(UUID id);
}
