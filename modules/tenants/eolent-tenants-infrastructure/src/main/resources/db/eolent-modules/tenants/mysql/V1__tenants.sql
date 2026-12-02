-- The tenants of the deployment (hub spec/tenancy.md section 1). Not tenant-scoped. utf8mb4_0900_bin: slugs compare
-- exactly, as on PostgreSQL.
create table eolent_tenant (
    id binary(16) not null primary key,
    slug varchar(63) not null,
    name varchar(200) not null,
    status varchar(16) not null,
    suspended_at datetime(6) null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    version varchar(64) not null,
    constraint uq_eolent_tenant_slug unique (slug),
    index ix_eolent_tenant_created (created_at, id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

-- Slugs that renames gave up, held for a cooldown.
create table eolent_tenant_released_slug (
    slug varchar(63) not null primary key,
    tenant_id binary(16) not null,
    released_at datetime(6) not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

-- The first administrator of a new tenant, until the identity module takes the address over.
create table eolent_tenant_pending_administrator (
    tenant_id binary(16) not null primary key,
    email varchar(254) not null,
    created_at datetime(6) not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
