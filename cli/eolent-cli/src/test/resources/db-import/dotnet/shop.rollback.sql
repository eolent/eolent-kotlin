-- Rollback of the adoption of the module Shop (postgresql), schema shop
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

-- step 4: products: put the mark back on an eolent_id that has the names of this script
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

-- step 5: products: name an index of the adoption's name that is not the adoption's
DO $eolent$
BEGIN
  IF to_regclass('"shop"."products_eolent_id_uq"') IS NOT NULL AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."products_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."products"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') THEN
    RAISE NOTICE 'the index % is not the one this adoption added: it is left as it is', '"shop"."products_eolent_id_uq"';
  END IF;
END
$eolent$;

-- step 6: products: drop the unique index that the adoption added
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."products_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."products"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."products"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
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

-- step 7: products: drop the check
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

-- step 8: products: drop eolent_id, if this adoption added it
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."products"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."products" DROP COLUMN eolent_id;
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

-- step 9: parties: put the mark back on an eolent_id that has the names of this script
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

-- step 10: parties: name an index of the adoption's name that is not the adoption's
DO $eolent$
BEGIN
  IF to_regclass('"shop"."parties_eolent_id_uq"') IS NOT NULL AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."parties_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."parties"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') THEN
    RAISE NOTICE 'the index % is not the one this adoption added: it is left as it is', '"shop"."parties_eolent_id_uq"';
  END IF;
END
$eolent$;

-- step 11: parties: drop the unique index that the adoption added
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."parties_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."parties"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."parties"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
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

-- step 12: parties: drop the check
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

-- step 13: parties: drop eolent_id, if this adoption added it
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."parties"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."parties" DROP COLUMN eolent_id;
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

-- step 14: orders: put the mark back on an eolent_id that has the names of this script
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

-- step 15: orders: name an index of the adoption's name that is not the adoption's
DO $eolent$
BEGIN
  IF to_regclass('"shop"."orders_eolent_id_uq"') IS NOT NULL AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."orders_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."orders"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') THEN
    RAISE NOTICE 'the index % is not the one this adoption added: it is left as it is', '"shop"."orders_eolent_id_uq"';
  END IF;
END
$eolent$;

-- step 16: orders: drop the unique index that the adoption added
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."orders_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."orders"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."orders"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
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

-- step 17: orders: drop the check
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

-- step 18: orders: drop eolent_id, if this adoption added it
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."orders"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."orders" DROP COLUMN eolent_id;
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

-- step 19: customers: put the mark back on an eolent_id that has the names of this script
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

-- step 20: customers: name an index of the adoption's name that is not the adoption's
DO $eolent$
BEGIN
  IF to_regclass('"shop"."customers_eolent_id_uq"') IS NOT NULL AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."customers_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."customers"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') THEN
    RAISE NOTICE 'the index % is not the one this adoption added: it is left as it is', '"shop"."customers_eolent_id_uq"';
  END IF;
END
$eolent$;

-- step 21: customers: drop the unique index that the adoption added
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."customers_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."customers"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."customers"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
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

-- step 22: customers: drop the check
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

-- step 23: customers: drop eolent_id, if this adoption added it
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."customers"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."customers" DROP COLUMN eolent_id;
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

-- step 24: categories: put the mark back on an eolent_id that has the names of this script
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

-- step 25: categories: name an index of the adoption's name that is not the adoption's
DO $eolent$
BEGIN
  IF to_regclass('"shop"."categories_eolent_id_uq"') IS NOT NULL AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."categories_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."categories"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') THEN
    RAISE NOTICE 'the index % is not the one this adoption added: it is left as it is', '"shop"."categories_eolent_id_uq"';
  END IF;
END
$eolent$;

-- step 26: categories: drop the unique index that the adoption added
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_index i JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0] WHERE i.indexrelid = to_regclass('"shop"."categories_eolent_id_uq"') AND i.indrelid = to_regclass('"shop"."categories"') AND i.indisunique AND i.indnatts = 1 AND a.attname = 'eolent_id') AND EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."categories"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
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

-- step 27: categories: drop the check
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

-- step 28: categories: drop eolent_id, if this adoption added it
DO $eolent$
BEGIN
  FOR attempt IN 1..240 LOOP
    BEGIN
      IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass('"shop"."categories"') AND a.attname = 'eolent_id' AND NOT a.attisdropped AND pg_catalog.col_description(a.attrelid, a.attnum) = 'eolent db import: added by the adoption of module Shop') THEN
        PERFORM set_config('lock_timeout', '500ms', true);
        ALTER TABLE "shop"."categories" DROP COLUMN eolent_id;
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
