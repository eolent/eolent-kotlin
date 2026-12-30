-- Rollback of the adoption of the module Shop (postgresql), schema public
-- Written by eolent db import, which has not run it. Do not edit: it is written again on the next import.
-- Removes what the adoption added to the tables of this report: the identifiers are gone for good.
--
-- Run it as a user that owns the tables, not as the application's user, statement by statement and NOT inside a transaction
-- (psql -v ON_ERROR_STOP=1 -f <file>, or sqlcmd -I -b -i <file>).
-- It can be run again after a stop at any statement.

-- step 1: no statement timeout in this session
SET statement_timeout = 0;

-- step 2: no lock timeout in this session, except where a statement sets its own
SET lock_timeout = 0;

-- step 3: list long transactions, which make the statements below wait
DO $eolent$
DECLARE t record;
BEGIN
  FOR t IN SELECT pid, usename, state, now() - xact_start AS age FROM pg_catalog.pg_stat_activity
           WHERE datname = current_database() AND pid <> pg_backend_pid() AND xact_start < now() - interval '5 seconds' ORDER BY xact_start
  LOOP
    RAISE NOTICE 'long transaction: process %, user %, %, open for %', t.pid, t.usename, t.state, t.age;
  END LOOP;
END
$eolent$;

-- step 4: directory_party: put the mark back on an eolent_id that has the names of this script
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"public"."directory_party"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) IS NULL) AND (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"public"."directory_party_eolent_id_uq"') AND i.indrelid = to_regclass('"public"."directory_party"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') OR EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"public"."directory_party"') AND conname = 'directory_party_eolent_id_nn')) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        COMMENT ON COLUMN "public"."directory_party".eolent_id IS 'eolent db import: added by the adoption of module Shop';
      END IF;
      RETURN;
    EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
      RAISE NOTICE 'the table is in use, trying again (attempt %)', attempt;
    END;
    PERFORM pg_sleep(1);
  END LOOP;
  RAISE EXCEPTION 'the lock was not got: run the script again when the long transactions have ended';
END
$eolent$;

-- step 5: directory_party: name an index of the adoption's name that is not the adoption's
DO $eolent$
BEGIN
  IF to_regclass('"public"."directory_party_eolent_id_uq"') IS NOT NULL AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"public"."directory_party_eolent_id_uq"') AND i.indrelid = to_regclass('"public"."directory_party"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') THEN
    RAISE NOTICE 'the index % is not the one this adoption added: it is left as it is', '"public"."directory_party_eolent_id_uq"';
  END IF;
END
$eolent$;

-- step 6: directory_party: drop the unique index that the adoption added
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"public"."directory_party_eolent_id_uq"') AND i.indrelid = to_regclass('"public"."directory_party"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"public"."directory_party"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        DROP INDEX "public"."directory_party_eolent_id_uq";
      END IF;
      RETURN;
    EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
      RAISE NOTICE 'the table is in use, trying again (attempt %)', attempt;
    END;
    PERFORM pg_sleep(1);
  END LOOP;
  RAISE EXCEPTION 'the lock was not got: run the script again when the long transactions have ended';
END
$eolent$;

-- step 7: directory_party: drop the check
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"public"."directory_party"') AND conname = 'directory_party_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_party" DROP CONSTRAINT "directory_party_eolent_id_nn";
      END IF;
      RETURN;
    EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
      RAISE NOTICE 'the table is in use, trying again (attempt %)', attempt;
    END;
    PERFORM pg_sleep(1);
  END LOOP;
  RAISE EXCEPTION 'the lock was not got: run the script again when the long transactions have ended';
END
$eolent$;

-- step 8: directory_party: drop eolent_id, if this adoption added it
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"public"."directory_party"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_party" DROP COLUMN eolent_id;
      END IF;
      RETURN;
    EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
      RAISE NOTICE 'the table is in use, trying again (attempt %)', attempt;
    END;
    PERFORM pg_sleep(1);
  END LOOP;
  RAISE EXCEPTION 'the lock was not got: run the script again when the long transactions have ended';
END
$eolent$;

-- step 9: directory_address: put the mark back on an eolent_id that has the names of this script
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"public"."directory_address"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) IS NULL) AND (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"public"."directory_address_eolent_id_uq"') AND i.indrelid = to_regclass('"public"."directory_address"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') OR EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"public"."directory_address"') AND conname = 'directory_address_eolent_id_nn')) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        COMMENT ON COLUMN "public"."directory_address".eolent_id IS 'eolent db import: added by the adoption of module Shop';
      END IF;
      RETURN;
    EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
      RAISE NOTICE 'the table is in use, trying again (attempt %)', attempt;
    END;
    PERFORM pg_sleep(1);
  END LOOP;
  RAISE EXCEPTION 'the lock was not got: run the script again when the long transactions have ended';
END
$eolent$;

-- step 10: directory_address: name an index of the adoption's name that is not the adoption's
DO $eolent$
BEGIN
  IF to_regclass('"public"."directory_address_eolent_id_uq"') IS NOT NULL AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"public"."directory_address_eolent_id_uq"') AND i.indrelid = to_regclass('"public"."directory_address"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') THEN
    RAISE NOTICE 'the index % is not the one this adoption added: it is left as it is', '"public"."directory_address_eolent_id_uq"';
  END IF;
END
$eolent$;

-- step 11: directory_address: drop the unique index that the adoption added
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"public"."directory_address_eolent_id_uq"') AND i.indrelid = to_regclass('"public"."directory_address"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"public"."directory_address"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        DROP INDEX "public"."directory_address_eolent_id_uq";
      END IF;
      RETURN;
    EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
      RAISE NOTICE 'the table is in use, trying again (attempt %)', attempt;
    END;
    PERFORM pg_sleep(1);
  END LOOP;
  RAISE EXCEPTION 'the lock was not got: run the script again when the long transactions have ended';
END
$eolent$;

-- step 12: directory_address: drop the check
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"public"."directory_address"') AND conname = 'directory_address_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_address" DROP CONSTRAINT "directory_address_eolent_id_nn";
      END IF;
      RETURN;
    EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
      RAISE NOTICE 'the table is in use, trying again (attempt %)', attempt;
    END;
    PERFORM pg_sleep(1);
  END LOOP;
  RAISE EXCEPTION 'the lock was not got: run the script again when the long transactions have ended';
END
$eolent$;

-- step 13: directory_address: drop eolent_id, if this adoption added it
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"public"."directory_address"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_address" DROP COLUMN eolent_id;
      END IF;
      RETURN;
    EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
      RAISE NOTICE 'the table is in use, trying again (attempt %)', attempt;
    END;
    PERFORM pg_sleep(1);
  END LOOP;
  RAISE EXCEPTION 'the lock was not got: run the script again when the long transactions have ended';
END
$eolent$;
