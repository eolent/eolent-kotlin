create table contract_shape (
    id binary(16) primary key,
    tenant_id binary(16) not null,
    attributes json,
    version bigint not null,
    index ix_contract_shape_tenant (tenant_id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
