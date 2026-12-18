create table register (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    title varchar(200) not null,
    number varchar(60),
    department_id binary(16),
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    index ix_register_tenant (tenant_id),
    index ix_register_department_id (tenant_id, department_id),
    unique index ux_register_number (tenant_id, number)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create table ticket (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    title varchar(200) not null,
    owner_user_id binary(16),
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    index ix_ticket_tenant (tenant_id),
    index ix_ticket_owner_user_id (tenant_id, owner_user_id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
