-- Sample shop, MySQL: the tables of sample-shop.postgresql.sql (eolent-dotnet) written for MySQL 8.4 and 9.7, run in
-- the database `shop`. Where MySQL differs: foreign keys are table constraints (MySQL ignores them on a column) and a
-- yes/no of a column is tinyint(1).
-- Integer keys, no tenant column, no Eolent columns, a composite key, local times and a view to be skipped.

CREATE TABLE shop.categories (
  category_id int AUTO_INCREMENT PRIMARY KEY,
  name        varchar(100) NOT NULL UNIQUE,
  parent_id   int,
  FOREIGN KEY (parent_id) REFERENCES shop.categories (category_id)
);

CREATE TABLE shop.products (
  product_id  int AUTO_INCREMENT PRIMARY KEY,
  sku         varchar(40)   NOT NULL UNIQUE,
  name        varchar(200)  NOT NULL,
  price       numeric(10,2) NOT NULL CHECK (price >= 0),
  category_id int           NOT NULL,
  added_on    datetime      NOT NULL DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (category_id) REFERENCES shop.categories (category_id)
);

CREATE TABLE shop.customers (
  customer_id int AUTO_INCREMENT PRIMARY KEY,
  email       varchar(254) NOT NULL UNIQUE,
  full_name   varchar(200) NOT NULL,
  created_at  timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);

CREATE TABLE shop.orders (
  order_id    bigint AUTO_INCREMENT PRIMARY KEY,
  customer_id int         NOT NULL,
  ordered_at  datetime    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  status      varchar(10) NOT NULL DEFAULT 'new' CHECK (status IN ('new', 'paid', 'shipped')),
  FOREIGN KEY (customer_id) REFERENCES shop.customers (customer_id)
);

-- Composite key: imported with eolent_id as its API identifier, like every other table.
CREATE TABLE shop.order_lines (
  order_id   bigint        NOT NULL,
  line_no    smallint      NOT NULL,
  product_id int           NOT NULL,
  quantity   integer       NOT NULL CHECK (quantity > 0),
  unit_price numeric(10,2) NOT NULL,
  PRIMARY KEY (order_id, line_no),
  FOREIGN KEY (order_id) REFERENCES shop.orders (order_id),
  FOREIGN KEY (product_id) REFERENCES shop.products (product_id)
);

-- One record over several tables that share one key (ADR 0018, decision 13): a party, what it is to the shop
-- (customer, supplier or both) and a person or a company part, chosen by kind ('P' or 'C'). The database accepts any
-- kind; only the shop's code knows the two. No column of these tables has a default.
CREATE TABLE shop.parties (
  party_id      int AUTO_INCREMENT PRIMARY KEY,
  name          varchar(200) NOT NULL,
  kind          varchar(1)   NOT NULL,
  registered_on date NOT NULL
);

CREATE TABLE shop.party_customers (
  party_id int PRIMARY KEY,
  FOREIGN KEY (party_id) REFERENCES shop.parties (party_id),
  credit_limit decimal(10,2) NOT NULL,
  price_level  smallint NOT NULL
);

CREATE TABLE shop.party_suppliers (
  party_id int PRIMARY KEY,
  FOREIGN KEY (party_id) REFERENCES shop.parties (party_id),
  payment_days integer NOT NULL
);

CREATE TABLE shop.party_persons (
  party_id int PRIMARY KEY,
  FOREIGN KEY (party_id) REFERENCES shop.parties (party_id),
  birth_date date
);

-- The shop reserves registration numbers that start with VOID-. The import reports the check and does not translate it.
CREATE TABLE shop.party_companies (
  party_id int PRIMARY KEY,
  FOREIGN KEY (party_id) REFERENCES shop.parties (party_id),
  registration_no varchar(30) NOT NULL CHECK (registration_no NOT LIKE 'VOID-%')
);

-- A view: the import lists it as skipped, never as an entity.
CREATE VIEW shop.product_list AS
  SELECT p.product_id, p.sku, p.name, p.price, c.name AS category
  FROM shop.products p JOIN shop.categories c ON c.category_id = p.category_id;

-- Seed data, inserted the way the shop inserts: with column lists and generated keys.
INSERT INTO shop.categories (name) VALUES ('Tea'), ('Coffee');
INSERT INTO shop.categories (name, parent_id) SELECT 'Green tea', category_id FROM shop.categories WHERE name = 'Tea';
INSERT INTO shop.products (sku, name, price, category_id) SELECT 'TEA-001', 'Sencha', 6.50, category_id FROM shop.categories WHERE name = 'Green tea';
INSERT INTO shop.products (sku, name, price, category_id) SELECT 'TEA-002', 'Assam', 4.20, category_id FROM shop.categories WHERE name = 'Tea';
INSERT INTO shop.products (sku, name, price, category_id) SELECT 'COF-001', 'Espresso beans', 12.00, category_id FROM shop.categories WHERE name = 'Coffee';
INSERT INTO shop.customers (email, full_name) VALUES ('jana@example.com', 'Jana Novak'), ('petr@example.com', 'Petr Svoboda');
INSERT INTO shop.orders (customer_id, status) SELECT customer_id, 'paid' FROM shop.customers WHERE email = 'jana@example.com';
INSERT INTO shop.order_lines (order_id, line_no, product_id, quantity, unit_price)
  SELECT o.order_id, 1, p.product_id, 2, p.price FROM shop.orders o, shop.products p WHERE p.sku = 'TEA-001';
INSERT INTO shop.order_lines (order_id, line_no, product_id, quantity, unit_price)
  SELECT o.order_id, 2, p.product_id, 1, p.price FROM shop.orders o, shop.products p WHERE p.sku = 'COF-001';
INSERT INTO shop.parties (name, kind, registered_on) VALUES ('Jana Novak', 'P', '2026-01-10'), ('Acme Trading', 'C', '2026-02-01'),
  ('Leaf Imports', 'C', '2026-03-05'), ('Walk-in guest', 'P', '2026-04-20');
INSERT INTO shop.party_persons (party_id) SELECT party_id FROM shop.parties WHERE name = 'Jana Novak';
INSERT INTO shop.party_companies (party_id, registration_no) SELECT party_id, 'REG-0001' FROM shop.parties WHERE name = 'Acme Trading';
INSERT INTO shop.party_companies (party_id, registration_no) SELECT party_id, 'REG-0002' FROM shop.parties WHERE name = 'Leaf Imports';
INSERT INTO shop.party_customers (party_id, credit_limit, price_level) SELECT party_id, 100, 1 FROM shop.parties WHERE name IN ('Jana Novak', 'Acme Trading');
INSERT INTO shop.party_suppliers (party_id, payment_days) SELECT party_id, 30 FROM shop.parties WHERE name IN ('Acme Trading', 'Leaf Imports');
