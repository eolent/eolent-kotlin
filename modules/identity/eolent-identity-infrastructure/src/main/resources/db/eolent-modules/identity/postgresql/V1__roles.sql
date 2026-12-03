-- The roles of the tenants (hub spec/permissions.md section 2). Tenant-scoped: every statement names the tenant.
create table eolent_identity_role (
    id uuid not null primary key,
    tenant_id uuid not null,
    name varchar(100) not null,
    normalized_name varchar(100) not null,
    description varchar(500) null,
    is_administrator boolean not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    version varchar(64) not null,
    constraint uq_eolent_identity_role_name unique (tenant_id, normalized_name)
);
create index ix_eolent_identity_role_created on eolent_identity_role (tenant_id, created_at, id);

-- The permissions granted to a role.
create table eolent_identity_role_grant (
    role_id uuid not null,
    tenant_id uuid not null,
    permission varchar(200) not null,
    created_at timestamp(6) with time zone not null,
    primary key (role_id, permission)
);

-- Who holds which role in a tenant.
create table eolent_identity_role_assignment (
    principal_id uuid not null,
    role_id uuid not null,
    tenant_id uuid not null,
    created_at timestamp(6) with time zone not null,
    primary key (principal_id, role_id)
);
create index ix_eolent_identity_role_assignment_tenant on eolent_identity_role_assignment (tenant_id, principal_id);
create index ix_eolent_identity_role_assignment_role on eolent_identity_role_assignment (role_id);
