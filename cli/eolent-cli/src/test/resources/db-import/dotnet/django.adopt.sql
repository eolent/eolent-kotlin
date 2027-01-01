-- Adoption script of the module Shop (postgresql), schema public
-- Written by eolent db import, which has not run it. Do not edit: it is written again on the next import.
-- BACK UP FIRST, and try it on a copy of the database with the other application's own tests.
--
-- Run it as a user that owns the tables, not as the application's user, statement by statement and NOT inside a transaction
-- (psql -v ON_ERROR_STOP=1 -f <file>; never --single-transaction, never a migration tool that wraps it in one).
-- It can be run again after a stop at any statement.
--
-- Tables and rows:
--   directory_address: 0 rows
--   directory_party: 4 rows
-- Disk space the fill needs: about 0 MB beyond what the tables use now (an estimate; the transaction log comes on top).
-- The fill writes every row: update triggers fire, and every row gets a new version.
--
-- NOT ANSWERED, or answered that it breaks the other application (compatibility in the report):
--   [no answer] Does any report, ETL job or replication copy these tables by column position or with a fixed column list?
--   [no answer] Are there triggers on these tables that filling the new column would fire with an effect that matters?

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

-- step 4: directory_address: add eolent_id, marked as added here
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"public"."directory_address"') AND attname = 'eolent_id' AND NOT attisdropped) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_address" ADD COLUMN eolent_id uuid;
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

-- step 5: directory_address: put the mark back on an eolent_id that has the names of this script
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

-- step 6: directory_address: stop at an eolent_id that this adoption did not add
DO $eolent$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"public"."directory_address"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
    RAISE EXCEPTION 'eolent_id of % is not a column that this adoption added: run eolent db import again', '"public"."directory_address"';
  END IF;
END
$eolent$;

-- step 7: directory_address: give new rows an identifier
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attrdef d JOIN pg_catalog.pg_attribute a ON a.attrelid = d.adrelid AND a.attnum = d.adnum WHERE d.adrelid = to_regclass('"public"."directory_address"') AND a.attname = 'eolent_id') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_address" ALTER COLUMN eolent_id SET DEFAULT uuidv7();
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

-- step 8: directory_address: give the existing rows an identifier, 5000 at a time
DO $eolent$
DECLARE
  eolent_last "public"."directory_address"."id"%TYPE;
  eolent_max "public"."directory_address"."id"%TYPE;
  eolent_upto "public"."directory_address"."id"%TYPE;
  eolent_attempt int;
BEGIN
  -- Rows added from now on have an identifier already, so the walk ends at the last key of now.
  SELECT "id" INTO eolent_max FROM "public"."directory_address" ORDER BY "id" DESC LIMIT 1;
  IF eolent_max IS NULL THEN RETURN; END IF;
  LOOP
    eolent_upto := NULL;
    IF eolent_last IS NULL THEN
      SELECT k INTO eolent_upto FROM (SELECT "id" AS k FROM "public"."directory_address" ORDER BY "id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1;
    ELSE
      EXECUTE 'SELECT k FROM (SELECT "id" AS k FROM "public"."directory_address" WHERE "id" > $1 ORDER BY "id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1' INTO eolent_upto USING eolent_last;
    END IF;
    EXIT WHEN eolent_upto IS NULL;
    eolent_attempt := 0;
    LOOP
      BEGIN
        PERFORM set_config('lock_timeout', '500ms', true);
        IF eolent_last IS NULL THEN
          EXECUTE 'UPDATE "public"."directory_address" SET eolent_id = uuidv7() WHERE "id" <= $1 AND eolent_id IS NULL' USING eolent_upto;
        ELSE
          EXECUTE 'UPDATE "public"."directory_address" SET eolent_id = uuidv7() WHERE "id" > $1 AND "id" <= $2 AND eolent_id IS NULL' USING eolent_last, eolent_upto;
        END IF;
        EXIT;
      EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
        eolent_attempt := eolent_attempt + 1;
        IF eolent_attempt >= 240 THEN RAISE; END IF;
      END;
      PERFORM pg_sleep(1);
    END LOOP;
    COMMIT;
    eolent_last := eolent_upto;
    EXIT WHEN eolent_last >= eolent_max;
  END LOOP;
END
$eolent$;

-- step 9: directory_address: a check that every row has an identifier, not yet verified
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"public"."directory_address"') AND attname = 'eolent_id' AND attnotnull) AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"public"."directory_address"') AND conname = 'directory_address_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_address" ADD CONSTRAINT "directory_address_eolent_id_nn" CHECK (eolent_id IS NOT NULL) NOT VALID;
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

-- step 10: directory_address: verify the check (writes go on meanwhile)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"public"."directory_address"') AND conname = 'directory_address_eolent_id_nn' AND NOT convalidated) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_address" VALIDATE CONSTRAINT "directory_address_eolent_id_nn";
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

-- step 11: directory_address: make eolent_id required (no new scan)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"public"."directory_address"') AND attname = 'eolent_id' AND attnotnull) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_address" ALTER COLUMN eolent_id SET NOT NULL;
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

-- step 12: directory_address: drop the check, which is no longer needed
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

-- step 13: directory_address: drop an index that a stopped run left invalid
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"public"."directory_address_eolent_id_uq"') AND i.indrelid = to_regclass('"public"."directory_address"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"public"."directory_address_eolent_id_uq"') AND NOT indisvalid) THEN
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

-- step 14: directory_address: the unique index, built while writes go on
CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS "directory_address_eolent_id_uq" ON "public"."directory_address" (eolent_id);

-- step 15: directory_address: check the index
DO $eolent$
BEGIN
  IF NOT (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"public"."directory_address_eolent_id_uq"') AND i.indrelid = to_regclass('"public"."directory_address"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"public"."directory_address_eolent_id_uq"') AND indisvalid)) THEN
    RAISE EXCEPTION 'the unique index of eolent_id is missing or invalid: run the script again; if another index has the name %, rename it first', '"public"."directory_address_eolent_id_uq"';
  END IF;
END
$eolent$;

-- step 16: directory_party: add eolent_id, marked as added here
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"public"."directory_party"') AND attname = 'eolent_id' AND NOT attisdropped) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_party" ADD COLUMN eolent_id uuid;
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

-- step 17: directory_party: put the mark back on an eolent_id that has the names of this script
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

-- step 18: directory_party: stop at an eolent_id that this adoption did not add
DO $eolent$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"public"."directory_party"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
    RAISE EXCEPTION 'eolent_id of % is not a column that this adoption added: run eolent db import again', '"public"."directory_party"';
  END IF;
END
$eolent$;

-- step 19: directory_party: give new rows an identifier
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attrdef d JOIN pg_catalog.pg_attribute a ON a.attrelid = d.adrelid AND a.attnum = d.adnum WHERE d.adrelid = to_regclass('"public"."directory_party"') AND a.attname = 'eolent_id') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_party" ALTER COLUMN eolent_id SET DEFAULT uuidv7();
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

-- step 20: directory_party: give the existing rows an identifier, 5000 at a time
DO $eolent$
DECLARE
  eolent_last "public"."directory_party"."id"%TYPE;
  eolent_max "public"."directory_party"."id"%TYPE;
  eolent_upto "public"."directory_party"."id"%TYPE;
  eolent_attempt int;
BEGIN
  -- Rows added from now on have an identifier already, so the walk ends at the last key of now.
  SELECT "id" INTO eolent_max FROM "public"."directory_party" ORDER BY "id" DESC LIMIT 1;
  IF eolent_max IS NULL THEN RETURN; END IF;
  LOOP
    eolent_upto := NULL;
    IF eolent_last IS NULL THEN
      SELECT k INTO eolent_upto FROM (SELECT "id" AS k FROM "public"."directory_party" ORDER BY "id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1;
    ELSE
      EXECUTE 'SELECT k FROM (SELECT "id" AS k FROM "public"."directory_party" WHERE "id" > $1 ORDER BY "id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1' INTO eolent_upto USING eolent_last;
    END IF;
    EXIT WHEN eolent_upto IS NULL;
    eolent_attempt := 0;
    LOOP
      BEGIN
        PERFORM set_config('lock_timeout', '500ms', true);
        IF eolent_last IS NULL THEN
          EXECUTE 'UPDATE "public"."directory_party" SET eolent_id = uuidv7() WHERE "id" <= $1 AND eolent_id IS NULL' USING eolent_upto;
        ELSE
          EXECUTE 'UPDATE "public"."directory_party" SET eolent_id = uuidv7() WHERE "id" > $1 AND "id" <= $2 AND eolent_id IS NULL' USING eolent_last, eolent_upto;
        END IF;
        EXIT;
      EXCEPTION WHEN lock_not_available OR deadlock_detected THEN
        eolent_attempt := eolent_attempt + 1;
        IF eolent_attempt >= 240 THEN RAISE; END IF;
      END;
      PERFORM pg_sleep(1);
    END LOOP;
    COMMIT;
    eolent_last := eolent_upto;
    EXIT WHEN eolent_last >= eolent_max;
  END LOOP;
END
$eolent$;

-- step 21: directory_party: a check that every row has an identifier, not yet verified
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"public"."directory_party"') AND attname = 'eolent_id' AND attnotnull) AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"public"."directory_party"') AND conname = 'directory_party_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_party" ADD CONSTRAINT "directory_party_eolent_id_nn" CHECK (eolent_id IS NOT NULL) NOT VALID;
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

-- step 22: directory_party: verify the check (writes go on meanwhile)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"public"."directory_party"') AND conname = 'directory_party_eolent_id_nn' AND NOT convalidated) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_party" VALIDATE CONSTRAINT "directory_party_eolent_id_nn";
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

-- step 23: directory_party: make eolent_id required (no new scan)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"public"."directory_party"') AND attname = 'eolent_id' AND attnotnull) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "public"."directory_party" ALTER COLUMN eolent_id SET NOT NULL;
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

-- step 24: directory_party: drop the check, which is no longer needed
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

-- step 25: directory_party: drop an index that a stopped run left invalid
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"public"."directory_party_eolent_id_uq"') AND i.indrelid = to_regclass('"public"."directory_party"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"public"."directory_party_eolent_id_uq"') AND NOT indisvalid) THEN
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

-- step 26: directory_party: the unique index, built while writes go on
CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS "directory_party_eolent_id_uq" ON "public"."directory_party" (eolent_id);

-- step 27: directory_party: check the index
DO $eolent$
BEGIN
  IF NOT (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"public"."directory_party_eolent_id_uq"') AND i.indrelid = to_regclass('"public"."directory_party"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"public"."directory_party_eolent_id_uq"') AND indisvalid)) THEN
    RAISE EXCEPTION 'the unique index of eolent_id is missing or invalid: run the script again; if another index has the name %, rename it first', '"public"."directory_party_eolent_id_uq"';
  END IF;
END
$eolent$;
