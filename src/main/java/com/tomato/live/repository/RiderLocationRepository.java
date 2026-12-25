package com.tomato.live.repository;

import com.tomato.live.entity.RiderLocation;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface RiderLocationRepository extends Repository<RiderLocation, UUID> {
    Optional<RiderLocation> findById(UUID riderId);

    boolean existsByIdAndUpdatedAtAfter(UUID riderId, Instant cutoff);

    @Modifying
    @Query(value = """
            insert into rider_locations (rider_id, latitude, longitude, updated_at)
            values (:riderId, :latitude, :longitude, :updatedAt)
            on conflict (rider_id) do update set
                latitude = excluded.latitude,
                longitude = excluded.longitude,
                updated_at = excluded.updated_at
            """, nativeQuery = true)
    void saveLatest(UUID riderId, double latitude, double longitude, Instant updatedAt);
}
