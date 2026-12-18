-- The departments of the tenants (hub ADR 0034, spec/record-access.md section 5): groups of people whose records they
-- share. A department is deactivated, never deleted. Tenant-scoped: every statement names the tenant.
create table eolent_identity_department (
    id uuid not null primary key,
    tenant_id uuid not null,
    name varchar(100) not null,
    normalized_name varchar(100) not null,
    is_active boolean not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    version varchar(64) not null,
    constraint uq_eolent_identity_department_name unique (tenant_id, normalized_name)
);
create index ix_eolent_identity_department_created on eolent_identity_department (tenant_id, created_at, id);

-- Who belongs to a department.
create table eolent_identity_department_member (
    department_id uuid not null,
    principal_id uuid not null,
    tenant_id uuid not null,
    created_at timestamp(6) with time zone not null,
    primary key (department_id, principal_id)
);
create index ix_eolent_identity_department_member_user on eolent_identity_department_member (tenant_id, principal_id);
