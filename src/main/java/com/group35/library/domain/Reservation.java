package com.group35.library.domain;

import jakarta.persistence.*;
import java.time.Instant;

/** A member's place in the waiting queue of an {@link Item}. */
@Entity
@Table(name = "reservations")
public class Reservation {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @ManyToOne(optional = false, fetch = FetchType.EAGER)
    @JoinColumn(name = "item_id")
    private Item item;
    @ManyToOne(optional = false, fetch = FetchType.EAGER)
    @JoinColumn(name = "member_id")
    private Member member;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ReservationStatus status = ReservationStatus.WAITING;
    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "assigned_copy_id")
    private Copy assignedCopy;
    @Column(name = "hold_until")
    private Instant holdUntil;
    /** Shown to the member for a CANCELLED reservation, e.g. "title withdrawn" (SR-12, SR-13; V2 migration). */
    @Column(name = "cancel_reason", length = 100)
    private String cancelReason;

    protected Reservation() { }

    public Reservation(Item item, Member member, Instant createdAt) {
        this.item = item;
        this.member = member;
        this.createdAt = createdAt;
    }

    public Long getId() { return id; }
    public Item getItem() { return item; }
    public Member getMember() { return member; }
    public Instant getCreatedAt() { return createdAt; }
    public ReservationStatus getStatus() { return status; }
    public Copy getAssignedCopy() { return assignedCopy; }
    public Instant getHoldUntil() { return holdUntil; }
    public String getCancelReason() { return cancelReason; }

    /** WAITING or READY: still in the queue / holding a copy (BR-06 limit, BR-10 cancellable). */
    public boolean isOpen() {
        return status == ReservationStatus.WAITING || status == ReservationStatus.READY;
    }

    /** BR-07: a READY hold expires only strictly after holdUntil (still valid at exactly holdUntil). */
    public boolean isHoldExpiredAt(Instant now) {
        return status == ReservationStatus.READY && holdUntil != null && now.isAfter(holdUntil);
    }

    public void setStatus(ReservationStatus status) { this.status = status; }
    public void setAssignedCopy(Copy assignedCopy) { this.assignedCopy = assignedCopy; }
    public void setHoldUntil(Instant holdUntil) { this.holdUntil = holdUntil; }
    public void setCancelReason(String cancelReason) { this.cancelReason = cancelReason; }
}
