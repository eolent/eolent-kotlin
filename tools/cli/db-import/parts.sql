-- Two tables that share a key, the only text in the part: a record is there when its part is, and its display field is the part's.
CREATE TABLE shop.members (member_id integer PRIMARY KEY, joined_on date NOT NULL);
CREATE TABLE shop.member_cards (member_id integer PRIMARY KEY, label varchar(40) NOT NULL, FOREIGN KEY (member_id) REFERENCES shop.members (member_id));
INSERT INTO shop.members (member_id, joined_on) VALUES (1, '2026-01-02'), (2, '2026-01-03'), (3, '2026-01-04');
-- Member 3 has no card.
INSERT INTO shop.member_cards (member_id, label) VALUES (1, 'Gold card'), (2, 'Silver card');
