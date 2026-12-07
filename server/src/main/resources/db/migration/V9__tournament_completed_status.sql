-- T06c2c terminal tournament persistence.
-- COMPLETED marks a tournament whose final standings have been confirmed.
-- The ENUM itself constrains this column to the supported aggregate states.
ALTER TABLE tournament
  MODIFY status ENUM('RECRUITING','REGISTRATION_CLOSED','CANCELLED','COMPLETED') NOT NULL;
