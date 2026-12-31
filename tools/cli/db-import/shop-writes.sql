-- What the shop goes on doing after the adoption: its own inserts and updates, with its column lists, as PostgreSQL takes them; for MySQL, whose sample has no schema, the check drops "shop.".
INSERT INTO shop.categories (name) VALUES ('Herbal');
INSERT INTO shop.products (sku, name, price, category_id) SELECT 'HRB-001', 'Peppermint', 3.10, category_id FROM shop.categories WHERE name = 'Herbal';
UPDATE shop.products SET price = 3.30 WHERE sku = 'HRB-001';
INSERT INTO shop.customers (email, full_name) VALUES ('eva@example.com', 'Eva Kral');
INSERT INTO shop.orders (customer_id, status) SELECT customer_id, 'new' FROM shop.customers WHERE email = 'eva@example.com';
UPDATE shop.orders SET status = 'paid' WHERE status = 'new';
INSERT INTO shop.order_lines (order_id, line_no, product_id, quantity, unit_price)
  SELECT o.order_id, 1, p.product_id, 1, p.price FROM shop.orders o JOIN shop.customers c ON c.customer_id = o.customer_id, shop.products p WHERE c.email = 'eva@example.com' AND p.sku = 'HRB-001';
INSERT INTO shop.parties (name, kind, registered_on) VALUES ('Herb House', 'C', '2026-05-02');
INSERT INTO shop.party_companies (party_id, registration_no) SELECT party_id, 'REG-0100' FROM shop.parties WHERE name = 'Herb House';
INSERT INTO shop.party_customers (party_id, credit_limit, price_level) SELECT party_id, 50, 1 FROM shop.parties WHERE name = 'Herb House';
UPDATE shop.party_customers SET credit_limit = 60 WHERE party_id = (SELECT party_id FROM shop.parties WHERE name = 'Herb House');
-- A delete, and the same name again.
DELETE FROM shop.order_lines WHERE product_id = (SELECT product_id FROM shop.products WHERE sku = 'HRB-001');
DELETE FROM shop.products WHERE sku = 'HRB-001';
INSERT INTO shop.products (sku, name, price, category_id) SELECT 'HRB-001', 'Peppermint', 3.10, category_id FROM shop.categories WHERE name = 'Herbal';
