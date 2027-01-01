-- Tables as another application made them, and the identifier the adoption added. MySQL has no xmin: a column of that
-- name stands for the version, so that one class serves both databases.
create table contract_item (
    item_id integer auto_increment primary key,
    name varchar(100) not null,
    eolent_id binary(16) default (uuid_to_bin(uuid())),
    xmin timestamp(6) not null default current_timestamp(6) on update current_timestamp(6),
    unique key contract_item_eolent_id (eolent_id)
);
create table contract_item_stock (
    item_id integer primary key,
    amount integer not null,
    xmin timestamp(6) not null default current_timestamp(6) on update current_timestamp(6)
);
