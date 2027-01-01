-- A table that keeps a category's key twice without a foreign key, on the sample shop; one row names no category.
CREATE TABLE shop.labels (id int PRIMARY KEY, category_id int NOT NULL, main int, code varchar(20));
INSERT INTO shop.labels (id, category_id, main) SELECT 1, MIN(category_id), MIN(category_id) FROM shop.categories;
INSERT INTO shop.labels (id, category_id, main) VALUES (2, 999999, 999999);
