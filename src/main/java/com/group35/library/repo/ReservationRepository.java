package com.group35.library.repo;

import com.group35.library.domain.Reservation;
import com.group35.library.domain.ReservationStatus;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ReservationRepository extends JpaRepository<Reservation, Long> {
    List<Reservation> findByItemIdAndStatusOrderByCreatedAtAscIdAsc(Long itemId, ReservationStatus status);
    List<Reservation> findByStatus(ReservationStatus status);
    List<Reservation> findByMemberIdOrderByCreatedAtDesc(Long memberId);
    boolean existsByItemIdAndMemberIdAndStatusIn(Long itemId, Long memberId, Collection<ReservationStatus> statuses);
    Optional<Reservation> findByAssignedCopyIdAndStatus(Long copyId, ReservationStatus status);
}
