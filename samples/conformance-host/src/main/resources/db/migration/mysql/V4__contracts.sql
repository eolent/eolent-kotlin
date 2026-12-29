create table partner (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    name varchar(200) not null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    index ix_partner_tenant (tenant_id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create table contract (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    number varchar(60) not null,
    title varchar(200) not null,
    code varchar(60),
    partner_id binary(16),
    serial_no bigint,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    unique index ux_contract_number (tenant_id, number),
    unique index ux_contract_code (tenant_id, code),
    unique index ux_contract_serial (tenant_id, serial_no)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
