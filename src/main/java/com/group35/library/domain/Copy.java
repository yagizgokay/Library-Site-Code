package com.group35.library.domain;

import jakarta.persistence.*;

/** A physical copy of an {@link Item}. {@code version} enables optimistic locking (BR-08). */
@Entity
@Table(name = "copies")
public class Copy {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false, unique = true, length = 30)
    private String barcode;
    @ManyToOne(optional = false, fetch = FetchType.EAGER)
    @JoinColumn(name = "item_id")
    private Item item;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private CopyState state = CopyState.AVAILABLE;
    /** BR-09: set only when the copy is WITHDRAWN (V2 migration). */
    @Enumerated(EnumType.STRING)
    @Column(name = "withdrawal_reason", length = 20)
    private WithdrawalReason withdrawalReason;
    @Version
    private long version;

    protected Copy() { }

    public Copy(String barcode, Item item) {
        this.barcode = barcode;
        this.item = item;
    }

    public Long getId() { return id; }
    public String getBarcode() { return barcode; }
    public Item getItem() { return item; }
    public CopyState getState() { return state; }
    public long getVersion() { return version; }
    public WithdrawalReason getWithdrawalReason() { return withdrawalReason; }

    public void setState(CopyState state) { this.state = state; }
    public void setWithdrawalReason(WithdrawalReason withdrawalReason) { this.withdrawalReason = withdrawalReason; }
}
