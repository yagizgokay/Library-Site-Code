package com.group35.library.domain;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "loans")
public class Loan {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @ManyToOne(optional = false, fetch = FetchType.EAGER)
    @JoinColumn(name = "copy_id")
    private Copy copy;
    @ManyToOne(optional = false, fetch = FetchType.EAGER)
    @JoinColumn(name = "member_id")
    private Member member;
    @Column(name = "loaned_at", nullable = false)
    private Instant loanedAt;
    @Column(name = "due_at", nullable = false)
    private Instant dueAt;
    @Column(name = "returned_at")
    private Instant returnedAt;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private LoanStatus status = LoanStatus.ACTIVE;

    protected Loan() { }

    public Loan(Copy copy, Member member, Instant loanedAt, Instant dueAt) {
        this.copy = copy;
        this.member = member;
        this.loanedAt = loanedAt;
        this.dueAt = dueAt;
    }

    public Long getId() { return id; }
    public Copy getCopy() { return copy; }
    public Member getMember() { return member; }
    public Instant getLoanedAt() { return loanedAt; }
    public Instant getDueAt() { return dueAt; }
    public Instant getReturnedAt() { return returnedAt; }
    public LoanStatus getStatus() { return status; }

    public void markReturned(Instant at) {
        this.returnedAt = at;
        this.status = LoanStatus.RETURNED;
    }

    public boolean isOverdue(Instant now) {
        return status == LoanStatus.ACTIVE && now.isAfter(dueAt);
    }
}
