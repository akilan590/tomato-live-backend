package com.tomato.live.repository;

import com.tomato.live.entity.Rider;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.Optional;
import java.util.UUID;

public interface RiderRepository extends JpaRepository<Rider, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Rider> findForUpdateById(UUID id);
}
