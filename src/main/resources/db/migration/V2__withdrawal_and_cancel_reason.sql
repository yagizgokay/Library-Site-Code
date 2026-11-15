-- LIB-31 (BR-09, SRS SR-11, SR-12, SR-13): reasons for withdrawn copies and cancelled reservations.
-- Additive and backward compatible: both columns are nullable with no default, so every row written
-- under V1 stays valid (NULL = no reason recorded; V1 had no withdrawal or cancel function that
-- needed one). No data is rewritten, V1 code ignores the new columns, and rolling back the
-- application to a V1 build only leaves unused columns. H2 and PostgreSQL syntax.
ALTER TABLE copies ADD COLUMN withdrawal_reason VARCHAR(20);
ALTER TABLE reservations ADD COLUMN cancel_reason VARCHAR(100);
