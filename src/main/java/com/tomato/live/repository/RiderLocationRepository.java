package com.tomato.live.repository;

import com.tomato.live.entity.RiderLocation;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RiderLocationRepository extends Repository<RiderLocation, UUID> {
    Optional<RiderLocation> findById(UUID riderId);

    boolean existsByIdAndUpdatedAtAfter(UUID riderId, Instant cutoff);

    // Haversine distance in kilometres, using Earth's mean radius of 6371 km.
    @Query(value = """
            select rider_id from (
                select l.rider_id, 2 * 6371 * asin(sqrt(least(1.0,
                    power(sin(radians(l.latitude - :lat) / 2), 2)
                    + cos(radians(:lat)) * cos(radians(l.latitude))
                    * power(sin(radians(l.longitude - :lng) / 2), 2)
                ))) as distance_km
                from rider_locations l join riders r on r.id = l.rider_id
                where r.active and r.available and r.capacity >= :slots and l.updated_at > :cutoff
            ) candidates
            where distance_km <= :radiusKm
            order by distance_km, rider_id
            """, nativeQuery = true)
    List<UUID> findNearby(double lat, double lng, double radiusKm, Instant cutoff, int slots);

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
