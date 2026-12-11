-- Preserve donor coordinate provenance independently from device-presence freshness.
-- Existing rows are intentionally marked unknown; historical coordinates are not
-- retroactively classified as GPS or manually selected.
BEGIN;

ALTER TABLE public.donors
    ADD COLUMN location_source VARCHAR(16) NOT NULL DEFAULT 'unknown';
ALTER TABLE public.donors
    ADD CONSTRAINT ck_donors_location_source
    CHECK (location_source IN ('device', 'manual_pin', 'unknown'));

ALTER TABLE public.donor_profiles
    ADD COLUMN location_source VARCHAR(16) NOT NULL DEFAULT 'unknown';
ALTER TABLE public.donor_profiles
    ADD CONSTRAINT ck_donor_profiles_location_source
    CHECK (location_source IN ('device', 'manual_pin', 'unknown'));

COMMIT;
