create table deal (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    name varchar(200) not null,
    amount decimal(18, 2) not null,
    discount decimal(5, 2) not null,
    state varchar(10) not null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    index ix_deal_name (tenant_id, name)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
