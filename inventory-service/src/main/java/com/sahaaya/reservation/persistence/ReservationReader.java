package com.sahaaya.reservation.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

public interface ReservationReader extends Repository<ReservationEntity, UUID> {
    @Transactional(readOnly = true)
    @Query("select r from ReservationEntity r left join fetch r.lines where r.id = :id")
    Optional<ReservationEntity> fetch(UUID id);
}
