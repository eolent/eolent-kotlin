create table contract_date (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    day date null,
    moment datetime(6) null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
