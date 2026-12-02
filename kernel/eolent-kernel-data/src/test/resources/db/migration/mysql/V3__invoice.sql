create table contract_invoice (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    series varchar(100) not null,
    number varchar(50) null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
