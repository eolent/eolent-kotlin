-- The roles of the tenants (hub spec/permissions.md section 2). Tenant-scoped: every statement names the tenant.
create table eolent_identity_role (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    name varchar(100) not null,
    normalized_name varchar(100) not null,
    description varchar(500) null,
    is_administrator boolean not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    version varchar(64) not null,
    constraint uq_eolent_identity_role_name unique (tenant_id, normalized_name)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_identity_role_created on eolent_identity_role (tenant_id, created_at, id);

-- The permissions granted to a role.
create table eolent_identity_role_grant (
    role_id binary(16) not null,
    tenant_id binary(16) not null,
    permission varchar(200) not null,
    created_at datetime(6) not null,
    primary key (role_id, permission)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

-- Who holds which role in a tenant.
create table eolent_identity_role_assignment (
    principal_id binary(16) not null,
    role_id binary(16) not null,
    tenant_id binary(16) not null,
    created_at datetime(6) not null,
    primary key (principal_id, role_id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_identity_role_assignment_tenant on eolent_identity_role_assignment (tenant_id, principal_id);
create index ix_eolent_identity_role_assignment_role on eolent_identity_role_assignment (role_id);
