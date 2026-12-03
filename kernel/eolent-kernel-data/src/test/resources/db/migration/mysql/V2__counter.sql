create table contract_counter (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    hits int not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
