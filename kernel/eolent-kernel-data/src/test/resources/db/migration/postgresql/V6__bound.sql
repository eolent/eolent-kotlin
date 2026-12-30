create table contract_product (
    id uuid primary key,
    name varchar(100) not null
);

create table contract_product_stock (
    id uuid primary key,
    amount integer not null
);
