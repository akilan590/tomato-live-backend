package com.tomato.live.repository;

import com.tomato.live.entity.RiderOffer;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface RiderOfferRepository extends JpaRepository<RiderOffer, UUID> {
}
