-- What only MySQL does, in an application with a table prefix, invented for the tests. Run in the database `legacy`,
-- with a sql_mode that lets zero dates in, as old applications have it.
SET SESSION sql_mode = '';

CREATE TABLE app_accounts (
  id          int unsigned AUTO_INCREMENT PRIMARY KEY,
  login       varchar(60) NOT NULL UNIQUE,
  active      tinyint(1) NOT NULL DEFAULT 1,
  verified    bit(1) NOT NULL DEFAULT b'0',
  level       tinyint(1) NOT NULL DEFAULT 0,
  visits      int unsigned NOT NULL DEFAULT 0,
  big_total   bigint unsigned NOT NULL DEFAULT 0,
  huge_total  bigint unsigned NOT NULL DEFAULT 0,
  plan        enum('free','paid','it''s') NOT NULL DEFAULT 'free',
  channels    set('mail','phone') NOT NULL DEFAULT '',
  born_on     date NOT NULL DEFAULT '0000-00-00',
  seen_at     datetime NULL,
  stamped_at  timestamp NULL,
  updated_at  timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  full_login  varchar(80) GENERATED ALWAYS AS (concat('user-', login)) VIRTUAL,
  api_token   char(32) NULL,
  ratio       double NULL,
  extra       json NULL
) COMMENT = 'People who sign in';

-- MyISAM: no transactions, and a foreign key written here is silently thrown away.
CREATE TABLE app_messages (
  id         bigint unsigned AUTO_INCREMENT PRIMARY KEY,
  account_id int unsigned NOT NULL,
  body       text NOT NULL
) ENGINE = MyISAM;

CREATE TABLE app_devices (
  id         binary(16) PRIMARY KEY DEFAULT (uuid_to_bin(uuid())),
  account_id int unsigned NOT NULL,
  kind       varchar(8) NOT NULL,
  FOREIGN KEY (account_id) REFERENCES app_accounts (id),
  CHECK (kind IN ('phone', 'tablet'))
);

CREATE TABLE app_visits (
  account_id int unsigned NOT NULL,
  at         datetime NOT NULL
);

-- Two names that differ only in case.
CREATE TABLE app_tags (id int AUTO_INCREMENT PRIMARY KEY, code varchar(20) COLLATE utf8mb4_0900_ai_ci NOT NULL UNIQUE);
CREATE TABLE app_Tags (id int AUTO_INCREMENT PRIMARY KEY, code varchar(20) COLLATE utf8mb4_bin NOT NULL UNIQUE);

CREATE VIEW app_active AS SELECT id, login FROM app_accounts WHERE active = 1;

CREATE TRIGGER app_devices_kind BEFORE INSERT ON app_devices FOR EACH ROW
  SET NEW.kind = lower(NEW.kind);

INSERT INTO app_accounts (login, level, big_total, huge_total, born_on, plan) VALUES
  ('jana', 0, 5, 18446744073709551615, '0000-00-00', 'free'),
  ('petr', 3, 9, 1, '1990-05-00', 'paid');
INSERT INTO app_devices (account_id, kind) SELECT id, 'phone' FROM app_accounts;
INSERT INTO app_messages (account_id, body) VALUES (1, 'secret message text');
