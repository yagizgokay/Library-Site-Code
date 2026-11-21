-- LIB-27 (review PR-LIB-22 re-review RR-01, C-01 / C-03): the database rejects state values outside the
-- domain enums and state combinations the services never write. H2 and PostgreSQL syntax.
--
-- Not additive in the data sense: Flyway fails on this migration (and the application does not start)
-- if any existing row violates a constraint. Run the checks in docs/operations.md
-- ("Migration notes: V3") against a long-lived database before deploying.
-- The enum lists must change together with the Java enums (a new value needs a new migration).

-- Allowed values (com.group35.library.domain enums, stored with EnumType.STRING)
ALTER TABLE copies ADD CONSTRAINT chk_copies_state
    CHECK (state IN ('AVAILABLE', 'LOANED', 'RESERVED', 'WITHDRAWN'));
ALTER TABLE copies ADD CONSTRAINT chk_copies_withdrawal_reason
    CHECK (withdrawal_reason IS NULL OR withdrawal_reason IN ('LOST', 'DAMAGED', 'OUTDATED', 'OTHER'));
ALTER TABLE loans ADD CONSTRAINT chk_loans_status
    CHECK (status IN ('ACTIVE', 'RETURNED'));
ALTER TABLE reservations ADD CONSTRAINT chk_reservations_status
    CHECK (status IN ('WAITING', 'READY', 'FULFILLED', 'CANCELLED', 'EXPIRED'));
ALTER TABLE members ADD CONSTRAINT chk_members_category
    CHECK (category IN ('STUDENT', 'ACADEMIC'));
ALTER TABLE members ADD CONSTRAINT chk_members_role
    CHECK (role IN ('MEMBER', 'LIBRARIAN'));

-- Consistent combinations (one direction only: closed reservations keep their copy and holdUntil,
-- see ReservationService.close and LoanService FULFILLED)
-- BR-07: a READY hold always has a copy and an end, otherwise it can never expire (C-03)
ALTER TABLE reservations ADD CONSTRAINT chk_reservations_ready_hold
    CHECK (status <> 'READY' OR (assigned_copy_id IS NOT NULL AND hold_until IS NOT NULL));
-- BR-09 / SR-11: a WITHDRAWN copy always records why
ALTER TABLE copies ADD CONSTRAINT chk_copies_withdrawn_reason
    CHECK (state <> 'WITHDRAWN' OR withdrawal_reason IS NOT NULL);
-- BR-11: a RETURNED loan always records when
ALTER TABLE loans ADD CONSTRAINT chk_loans_returned_at
    CHECK (status <> 'RETURNED' OR returned_at IS NOT NULL);
