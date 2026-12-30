create table contract_product (
    id binary(16) primary key,
    name varchar(100) not null
);

create table contract_product_stock (
    id binary(16) primary key,
    amount integer not null
);
