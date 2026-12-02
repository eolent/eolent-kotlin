-- The users of the tenants. Tenant-scoped: every statement names the tenant.
create table eolent_identity_principal (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    kind varchar(16) not null,
    email varchar(254) not null,
    display_name varchar(200) null,
    status varchar(16) not null,
    source varchar(32) not null,
    issuer varchar(500) null,
    subject varchar(200) null,
    last_seen_at datetime(6) null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    version varchar(64) not null,
    constraint uq_eolent_identity_principal_email unique (tenant_id, email)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_identity_principal_created on eolent_identity_principal (tenant_id, created_at, id);
