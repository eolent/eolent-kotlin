-- Adoption script of the module Shop (postgresql), schema shop
-- Written by eolent db import, which has not run it. Do not edit: it is written again on the next import.
-- BACK UP FIRST, and try it on a copy of the database with the other application's own tests.
--
-- Run it as a user that owns the tables, not as the application's user, statement by statement and NOT inside a transaction
-- (psql -v ON_ERROR_STOP=1 -f <file>; never --single-transaction, never a migration tool that wraps it in one).
-- It can be run again after a stop at any statement.
--
-- Tables and rows:
--   categories: 3 rows
--   customers: 2 rows
--   orders: 1 rows
--   parties: 4 rows
--   products: 3 rows
-- Disk space the fill needs: about 0 MB beyond what the tables use now (an estimate; the transaction log comes on top).
-- The fill writes every row: update triggers fire, and every row gets a new version.
--
-- NOT ANSWERED, or answered that it breaks the other application (compatibility in the report):
--   [no answer] Does any code insert without a column list (INSERT INTO t VALUES (...)) or read by column position (SELECT * mapped by index)? A new column breaks both.
--   [no answer] Does the other application's ORM compare its model with the database and drop or refuse columns it does not know (schema update, push or validate at deploy)?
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

-- step 4: categories: add eolent_id, marked as added here
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."categories"') AND attname = 'eolent_id' AND NOT attisdropped) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."categories" ADD COLUMN eolent_id uuid;
        COMMENT ON COLUMN "shop"."categories".eolent_id IS 'eolent db import: added by the adoption of module Shop';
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

-- step 5: categories: put the mark back on an eolent_id that has the names of this script
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."categories"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) IS NULL) AND (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."categories_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."categories"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') OR EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."categories"') AND conname = 'categories_eolent_id_nn')) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        COMMENT ON COLUMN "shop"."categories".eolent_id IS 'eolent db import: added by the adoption of module Shop';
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

-- step 6: categories: stop at an eolent_id that this adoption did not add
DO $eolent$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."categories"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
    RAISE EXCEPTION 'eolent_id of % is not a column that this adoption added: run eolent db import again', '"shop"."categories"';
  END IF;
END
$eolent$;

-- step 7: categories: give new rows an identifier
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attrdef d JOIN pg_catalog.pg_attribute a ON a.attrelid = d.adrelid AND a.attnum = d.adnum WHERE d.adrelid = to_regclass('"shop"."categories"') AND a.attname = 'eolent_id') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."categories" ALTER COLUMN eolent_id SET DEFAULT uuidv7();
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

-- step 8: categories: give the existing rows an identifier, 5000 at a time
DO $eolent$
DECLARE
  eolent_last "shop"."categories"."category_id"%TYPE;
  eolent_max "shop"."categories"."category_id"%TYPE;
  eolent_upto "shop"."categories"."category_id"%TYPE;
  eolent_attempt int;
BEGIN
  -- Rows added from now on have an identifier already, so the walk ends at the last key of now.
  SELECT "category_id" INTO eolent_max FROM "shop"."categories" ORDER BY "category_id" DESC LIMIT 1;
  IF eolent_max IS NULL THEN RETURN; END IF;
  LOOP
    eolent_upto := NULL;
    IF eolent_last IS NULL THEN
      SELECT k INTO eolent_upto FROM (SELECT "category_id" AS k FROM "shop"."categories" ORDER BY "category_id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1;
    ELSE
      EXECUTE 'SELECT k FROM (SELECT "category_id" AS k FROM "shop"."categories" WHERE "category_id" > $1 ORDER BY "category_id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1' INTO eolent_upto USING eolent_last;
    END IF;
    EXIT WHEN eolent_upto IS NULL;
    eolent_attempt := 0;
    LOOP
      BEGIN
        PERFORM set_config('lock_timeout', '500ms', true);
        IF eolent_last IS NULL THEN
          EXECUTE 'UPDATE "shop"."categories" SET eolent_id = uuidv7() WHERE "category_id" <= $1 AND eolent_id IS NULL' USING eolent_upto;
        ELSE
          EXECUTE 'UPDATE "shop"."categories" SET eolent_id = uuidv7() WHERE "category_id" > $1 AND "category_id" <= $2 AND eolent_id IS NULL' USING eolent_last, eolent_upto;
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

-- step 9: categories: a check that every row has an identifier, not yet verified
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."categories"') AND attname = 'eolent_id' AND attnotnull) AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."categories"') AND conname = 'categories_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."categories" ADD CONSTRAINT "categories_eolent_id_nn" CHECK (eolent_id IS NOT NULL) NOT VALID;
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

-- step 10: categories: verify the check (writes go on meanwhile)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."categories"') AND conname = 'categories_eolent_id_nn' AND NOT convalidated) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."categories" VALIDATE CONSTRAINT "categories_eolent_id_nn";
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

-- step 11: categories: make eolent_id required (no new scan)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."categories"') AND attname = 'eolent_id' AND attnotnull) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."categories" ALTER COLUMN eolent_id SET NOT NULL;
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

-- step 12: categories: drop the check, which is no longer needed
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."categories"') AND conname = 'categories_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."categories" DROP CONSTRAINT "categories_eolent_id_nn";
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

-- step 13: categories: drop an index that a stopped run left invalid
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."categories_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."categories"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"shop"."categories_eolent_id_uq"') AND NOT indisvalid) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        DROP INDEX "shop"."categories_eolent_id_uq";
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

-- step 14: categories: the unique index, built while writes go on
CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS "categories_eolent_id_uq" ON "shop"."categories" (eolent_id);

-- step 15: categories: check the index
DO $eolent$
BEGIN
  IF NOT (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."categories_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."categories"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"shop"."categories_eolent_id_uq"') AND indisvalid)) THEN
    RAISE EXCEPTION 'the unique index of eolent_id is missing or invalid: run the script again; if another index has the name %, rename it first', '"shop"."categories_eolent_id_uq"';
  END IF;
END
$eolent$;

-- step 16: customers: add eolent_id, marked as added here
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."customers"') AND attname = 'eolent_id' AND NOT attisdropped) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."customers" ADD COLUMN eolent_id uuid;
        COMMENT ON COLUMN "shop"."customers".eolent_id IS 'eolent db import: added by the adoption of module Shop';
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

-- step 17: customers: put the mark back on an eolent_id that has the names of this script
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."customers"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) IS NULL) AND (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."customers_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."customers"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') OR EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."customers"') AND conname = 'customers_eolent_id_nn')) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        COMMENT ON COLUMN "shop"."customers".eolent_id IS 'eolent db import: added by the adoption of module Shop';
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

-- step 18: customers: stop at an eolent_id that this adoption did not add
DO $eolent$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."customers"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
    RAISE EXCEPTION 'eolent_id of % is not a column that this adoption added: run eolent db import again', '"shop"."customers"';
  END IF;
END
$eolent$;

-- step 19: customers: give new rows an identifier
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attrdef d JOIN pg_catalog.pg_attribute a ON a.attrelid = d.adrelid AND a.attnum = d.adnum WHERE d.adrelid = to_regclass('"shop"."customers"') AND a.attname = 'eolent_id') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."customers" ALTER COLUMN eolent_id SET DEFAULT uuidv7();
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

-- step 20: customers: give the existing rows an identifier, 5000 at a time
DO $eolent$
DECLARE
  eolent_last "shop"."customers"."customer_id"%TYPE;
  eolent_max "shop"."customers"."customer_id"%TYPE;
  eolent_upto "shop"."customers"."customer_id"%TYPE;
  eolent_attempt int;
BEGIN
  -- Rows added from now on have an identifier already, so the walk ends at the last key of now.
  SELECT "customer_id" INTO eolent_max FROM "shop"."customers" ORDER BY "customer_id" DESC LIMIT 1;
  IF eolent_max IS NULL THEN RETURN; END IF;
  LOOP
    eolent_upto := NULL;
    IF eolent_last IS NULL THEN
      SELECT k INTO eolent_upto FROM (SELECT "customer_id" AS k FROM "shop"."customers" ORDER BY "customer_id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1;
    ELSE
      EXECUTE 'SELECT k FROM (SELECT "customer_id" AS k FROM "shop"."customers" WHERE "customer_id" > $1 ORDER BY "customer_id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1' INTO eolent_upto USING eolent_last;
    END IF;
    EXIT WHEN eolent_upto IS NULL;
    eolent_attempt := 0;
    LOOP
      BEGIN
        PERFORM set_config('lock_timeout', '500ms', true);
        IF eolent_last IS NULL THEN
          EXECUTE 'UPDATE "shop"."customers" SET eolent_id = uuidv7() WHERE "customer_id" <= $1 AND eolent_id IS NULL' USING eolent_upto;
        ELSE
          EXECUTE 'UPDATE "shop"."customers" SET eolent_id = uuidv7() WHERE "customer_id" > $1 AND "customer_id" <= $2 AND eolent_id IS NULL' USING eolent_last, eolent_upto;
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

-- step 21: customers: a check that every row has an identifier, not yet verified
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."customers"') AND attname = 'eolent_id' AND attnotnull) AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."customers"') AND conname = 'customers_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."customers" ADD CONSTRAINT "customers_eolent_id_nn" CHECK (eolent_id IS NOT NULL) NOT VALID;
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

-- step 22: customers: verify the check (writes go on meanwhile)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."customers"') AND conname = 'customers_eolent_id_nn' AND NOT convalidated) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."customers" VALIDATE CONSTRAINT "customers_eolent_id_nn";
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

-- step 23: customers: make eolent_id required (no new scan)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."customers"') AND attname = 'eolent_id' AND attnotnull) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."customers" ALTER COLUMN eolent_id SET NOT NULL;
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

-- step 24: customers: drop the check, which is no longer needed
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."customers"') AND conname = 'customers_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."customers" DROP CONSTRAINT "customers_eolent_id_nn";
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

-- step 25: customers: drop an index that a stopped run left invalid
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."customers_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."customers"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"shop"."customers_eolent_id_uq"') AND NOT indisvalid) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        DROP INDEX "shop"."customers_eolent_id_uq";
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

-- step 26: customers: the unique index, built while writes go on
CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS "customers_eolent_id_uq" ON "shop"."customers" (eolent_id);

-- step 27: customers: check the index
DO $eolent$
BEGIN
  IF NOT (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."customers_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."customers"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"shop"."customers_eolent_id_uq"') AND indisvalid)) THEN
    RAISE EXCEPTION 'the unique index of eolent_id is missing or invalid: run the script again; if another index has the name %, rename it first', '"shop"."customers_eolent_id_uq"';
  END IF;
END
$eolent$;

-- step 28: orders: add eolent_id, marked as added here
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."orders"') AND attname = 'eolent_id' AND NOT attisdropped) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."orders" ADD COLUMN eolent_id uuid;
        COMMENT ON COLUMN "shop"."orders".eolent_id IS 'eolent db import: added by the adoption of module Shop';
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

-- step 29: orders: put the mark back on an eolent_id that has the names of this script
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."orders"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) IS NULL) AND (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."orders_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."orders"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') OR EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."orders"') AND conname = 'orders_eolent_id_nn')) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        COMMENT ON COLUMN "shop"."orders".eolent_id IS 'eolent db import: added by the adoption of module Shop';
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

-- step 30: orders: stop at an eolent_id that this adoption did not add
DO $eolent$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."orders"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
    RAISE EXCEPTION 'eolent_id of % is not a column that this adoption added: run eolent db import again', '"shop"."orders"';
  END IF;
END
$eolent$;

-- step 31: orders: give new rows an identifier
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attrdef d JOIN pg_catalog.pg_attribute a ON a.attrelid = d.adrelid AND a.attnum = d.adnum WHERE d.adrelid = to_regclass('"shop"."orders"') AND a.attname = 'eolent_id') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."orders" ALTER COLUMN eolent_id SET DEFAULT uuidv7();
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

-- step 32: orders: give the existing rows an identifier, 5000 at a time
DO $eolent$
DECLARE
  eolent_last "shop"."orders"."order_id"%TYPE;
  eolent_max "shop"."orders"."order_id"%TYPE;
  eolent_upto "shop"."orders"."order_id"%TYPE;
  eolent_attempt int;
BEGIN
  -- Rows added from now on have an identifier already, so the walk ends at the last key of now.
  SELECT "order_id" INTO eolent_max FROM "shop"."orders" ORDER BY "order_id" DESC LIMIT 1;
  IF eolent_max IS NULL THEN RETURN; END IF;
  LOOP
    eolent_upto := NULL;
    IF eolent_last IS NULL THEN
      SELECT k INTO eolent_upto FROM (SELECT "order_id" AS k FROM "shop"."orders" ORDER BY "order_id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1;
    ELSE
      EXECUTE 'SELECT k FROM (SELECT "order_id" AS k FROM "shop"."orders" WHERE "order_id" > $1 ORDER BY "order_id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1' INTO eolent_upto USING eolent_last;
    END IF;
    EXIT WHEN eolent_upto IS NULL;
    eolent_attempt := 0;
    LOOP
      BEGIN
        PERFORM set_config('lock_timeout', '500ms', true);
        IF eolent_last IS NULL THEN
          EXECUTE 'UPDATE "shop"."orders" SET eolent_id = uuidv7() WHERE "order_id" <= $1 AND eolent_id IS NULL' USING eolent_upto;
        ELSE
          EXECUTE 'UPDATE "shop"."orders" SET eolent_id = uuidv7() WHERE "order_id" > $1 AND "order_id" <= $2 AND eolent_id IS NULL' USING eolent_last, eolent_upto;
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

-- step 33: orders: a check that every row has an identifier, not yet verified
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."orders"') AND attname = 'eolent_id' AND attnotnull) AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."orders"') AND conname = 'orders_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."orders" ADD CONSTRAINT "orders_eolent_id_nn" CHECK (eolent_id IS NOT NULL) NOT VALID;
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

-- step 34: orders: verify the check (writes go on meanwhile)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."orders"') AND conname = 'orders_eolent_id_nn' AND NOT convalidated) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."orders" VALIDATE CONSTRAINT "orders_eolent_id_nn";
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

-- step 35: orders: make eolent_id required (no new scan)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."orders"') AND attname = 'eolent_id' AND attnotnull) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."orders" ALTER COLUMN eolent_id SET NOT NULL;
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

-- step 36: orders: drop the check, which is no longer needed
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."orders"') AND conname = 'orders_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."orders" DROP CONSTRAINT "orders_eolent_id_nn";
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

-- step 37: orders: drop an index that a stopped run left invalid
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."orders_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."orders"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"shop"."orders_eolent_id_uq"') AND NOT indisvalid) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        DROP INDEX "shop"."orders_eolent_id_uq";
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

-- step 38: orders: the unique index, built while writes go on
CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS "orders_eolent_id_uq" ON "shop"."orders" (eolent_id);

-- step 39: orders: check the index
DO $eolent$
BEGIN
  IF NOT (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."orders_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."orders"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"shop"."orders_eolent_id_uq"') AND indisvalid)) THEN
    RAISE EXCEPTION 'the unique index of eolent_id is missing or invalid: run the script again; if another index has the name %, rename it first', '"shop"."orders_eolent_id_uq"';
  END IF;
END
$eolent$;

-- step 40: parties: add eolent_id, marked as added here
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."parties"') AND attname = 'eolent_id' AND NOT attisdropped) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."parties" ADD COLUMN eolent_id uuid;
        COMMENT ON COLUMN "shop"."parties".eolent_id IS 'eolent db import: added by the adoption of module Shop';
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

-- step 41: parties: put the mark back on an eolent_id that has the names of this script
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."parties"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) IS NULL) AND (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."parties_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."parties"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') OR EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."parties"') AND conname = 'parties_eolent_id_nn')) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        COMMENT ON COLUMN "shop"."parties".eolent_id IS 'eolent db import: added by the adoption of module Shop';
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

-- step 42: parties: stop at an eolent_id that this adoption did not add
DO $eolent$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."parties"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
    RAISE EXCEPTION 'eolent_id of % is not a column that this adoption added: run eolent db import again', '"shop"."parties"';
  END IF;
END
$eolent$;

-- step 43: parties: give new rows an identifier
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attrdef d JOIN pg_catalog.pg_attribute a ON a.attrelid = d.adrelid AND a.attnum = d.adnum WHERE d.adrelid = to_regclass('"shop"."parties"') AND a.attname = 'eolent_id') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."parties" ALTER COLUMN eolent_id SET DEFAULT uuidv7();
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

-- step 44: parties: give the existing rows an identifier, 5000 at a time
DO $eolent$
DECLARE
  eolent_last "shop"."parties"."party_id"%TYPE;
  eolent_max "shop"."parties"."party_id"%TYPE;
  eolent_upto "shop"."parties"."party_id"%TYPE;
  eolent_attempt int;
BEGIN
  -- Rows added from now on have an identifier already, so the walk ends at the last key of now.
  SELECT "party_id" INTO eolent_max FROM "shop"."parties" ORDER BY "party_id" DESC LIMIT 1;
  IF eolent_max IS NULL THEN RETURN; END IF;
  LOOP
    eolent_upto := NULL;
    IF eolent_last IS NULL THEN
      SELECT k INTO eolent_upto FROM (SELECT "party_id" AS k FROM "shop"."parties" ORDER BY "party_id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1;
    ELSE
      EXECUTE 'SELECT k FROM (SELECT "party_id" AS k FROM "shop"."parties" WHERE "party_id" > $1 ORDER BY "party_id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1' INTO eolent_upto USING eolent_last;
    END IF;
    EXIT WHEN eolent_upto IS NULL;
    eolent_attempt := 0;
    LOOP
      BEGIN
        PERFORM set_config('lock_timeout', '500ms', true);
        IF eolent_last IS NULL THEN
          EXECUTE 'UPDATE "shop"."parties" SET eolent_id = uuidv7() WHERE "party_id" <= $1 AND eolent_id IS NULL' USING eolent_upto;
        ELSE
          EXECUTE 'UPDATE "shop"."parties" SET eolent_id = uuidv7() WHERE "party_id" > $1 AND "party_id" <= $2 AND eolent_id IS NULL' USING eolent_last, eolent_upto;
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

-- step 45: parties: a check that every row has an identifier, not yet verified
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."parties"') AND attname = 'eolent_id' AND attnotnull) AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."parties"') AND conname = 'parties_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."parties" ADD CONSTRAINT "parties_eolent_id_nn" CHECK (eolent_id IS NOT NULL) NOT VALID;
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

-- step 46: parties: verify the check (writes go on meanwhile)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."parties"') AND conname = 'parties_eolent_id_nn' AND NOT convalidated) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."parties" VALIDATE CONSTRAINT "parties_eolent_id_nn";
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

-- step 47: parties: make eolent_id required (no new scan)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."parties"') AND attname = 'eolent_id' AND attnotnull) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."parties" ALTER COLUMN eolent_id SET NOT NULL;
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

-- step 48: parties: drop the check, which is no longer needed
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."parties"') AND conname = 'parties_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."parties" DROP CONSTRAINT "parties_eolent_id_nn";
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

-- step 49: parties: drop an index that a stopped run left invalid
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."parties_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."parties"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"shop"."parties_eolent_id_uq"') AND NOT indisvalid) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        DROP INDEX "shop"."parties_eolent_id_uq";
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

-- step 50: parties: the unique index, built while writes go on
CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS "parties_eolent_id_uq" ON "shop"."parties" (eolent_id);

-- step 51: parties: check the index
DO $eolent$
BEGIN
  IF NOT (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."parties_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."parties"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"shop"."parties_eolent_id_uq"') AND indisvalid)) THEN
    RAISE EXCEPTION 'the unique index of eolent_id is missing or invalid: run the script again; if another index has the name %, rename it first', '"shop"."parties_eolent_id_uq"';
  END IF;
END
$eolent$;

-- step 52: products: add eolent_id, marked as added here
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."products"') AND attname = 'eolent_id' AND NOT attisdropped) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."products" ADD COLUMN eolent_id uuid;
        COMMENT ON COLUMN "shop"."products".eolent_id IS 'eolent db import: added by the adoption of module Shop';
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

-- step 53: products: put the mark back on an eolent_id that has the names of this script
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."products"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) IS NULL) AND (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."products_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."products"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') OR EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."products"') AND conname = 'products_eolent_id_nn')) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        COMMENT ON COLUMN "shop"."products".eolent_id IS 'eolent db import: added by the adoption of module Shop';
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

-- step 54: products: stop at an eolent_id that this adoption did not add
DO $eolent$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."products"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
    RAISE EXCEPTION 'eolent_id of % is not a column that this adoption added: run eolent db import again', '"shop"."products"';
  END IF;
END
$eolent$;

-- step 55: products: give new rows an identifier
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attrdef d JOIN pg_catalog.pg_attribute a ON a.attrelid = d.adrelid AND a.attnum = d.adnum WHERE d.adrelid = to_regclass('"shop"."products"') AND a.attname = 'eolent_id') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."products" ALTER COLUMN eolent_id SET DEFAULT uuidv7();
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

-- step 56: products: give the existing rows an identifier, 5000 at a time
DO $eolent$
DECLARE
  eolent_last "shop"."products"."product_id"%TYPE;
  eolent_max "shop"."products"."product_id"%TYPE;
  eolent_upto "shop"."products"."product_id"%TYPE;
  eolent_attempt int;
BEGIN
  -- Rows added from now on have an identifier already, so the walk ends at the last key of now.
  SELECT "product_id" INTO eolent_max FROM "shop"."products" ORDER BY "product_id" DESC LIMIT 1;
  IF eolent_max IS NULL THEN RETURN; END IF;
  LOOP
    eolent_upto := NULL;
    IF eolent_last IS NULL THEN
      SELECT k INTO eolent_upto FROM (SELECT "product_id" AS k FROM "shop"."products" ORDER BY "product_id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1;
    ELSE
      EXECUTE 'SELECT k FROM (SELECT "product_id" AS k FROM "shop"."products" WHERE "product_id" > $1 ORDER BY "product_id" LIMIT 5000) AS b ORDER BY k DESC LIMIT 1' INTO eolent_upto USING eolent_last;
    END IF;
    EXIT WHEN eolent_upto IS NULL;
    eolent_attempt := 0;
    LOOP
      BEGIN
        PERFORM set_config('lock_timeout', '500ms', true);
        IF eolent_last IS NULL THEN
          EXECUTE 'UPDATE "shop"."products" SET eolent_id = uuidv7() WHERE "product_id" <= $1 AND eolent_id IS NULL' USING eolent_upto;
        ELSE
          EXECUTE 'UPDATE "shop"."products" SET eolent_id = uuidv7() WHERE "product_id" > $1 AND "product_id" <= $2 AND eolent_id IS NULL' USING eolent_last, eolent_upto;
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

-- step 57: products: a check that every row has an identifier, not yet verified
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."products"') AND attname = 'eolent_id' AND attnotnull) AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."products"') AND conname = 'products_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."products" ADD CONSTRAINT "products_eolent_id_nn" CHECK (eolent_id IS NOT NULL) NOT VALID;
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

-- step 58: products: verify the check (writes go on meanwhile)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."products"') AND conname = 'products_eolent_id_nn' AND NOT convalidated) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."products" VALIDATE CONSTRAINT "products_eolent_id_nn";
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

-- step 59: products: make eolent_id required (no new scan)
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid = to_regclass('"shop"."products"') AND attname = 'eolent_id' AND attnotnull) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."products" ALTER COLUMN eolent_id SET NOT NULL;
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

-- step 60: products: drop the check, which is no longer needed
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conrelid = to_regclass('"shop"."products"') AND conname = 'products_eolent_id_nn') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."products" DROP CONSTRAINT "products_eolent_id_nn";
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

-- step 61: products: drop an index that a stopped run left invalid
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."products_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."products"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"shop"."products_eolent_id_uq"') AND NOT indisvalid) THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        DROP INDEX "shop"."products_eolent_id_uq";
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

-- step 62: products: the unique index, built while writes go on
CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS "products_eolent_id_uq" ON "shop"."products" (eolent_id);

-- step 63: products: check the index
DO $eolent$
BEGIN
  IF NOT (EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."products_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."products"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_index WHERE indexrelid = to_regclass('"shop"."products_eolent_id_uq"') AND indisvalid)) THEN
    RAISE EXCEPTION 'the unique index of eolent_id is missing or invalid: run the script again; if another index has the name %, rename it first', '"shop"."products_eolent_id_uq"';
  END IF;
END
$eolent$;
