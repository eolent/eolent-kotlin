-- The departments of the tenants (hub ADR 0034, spec/record-access.md section 5): groups of people whose records they
-- share. A department is deactivated, never deleted. Tenant-scoped: every statement names the tenant.
create table eolent_identity_department (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    name varchar(100) not null,
    normalized_name varchar(100) not null,
    is_active boolean not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    version varchar(64) not null,
    constraint uq_eolent_identity_department_name unique (tenant_id, normalized_name)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_identity_department_created on eolent_identity_department (tenant_id, created_at, id);

-- Who belongs to a department.
create table eolent_identity_department_member (
    department_id binary(16) not null,
    principal_id binary(16) not null,
    tenant_id binary(16) not null,
    created_at datetime(6) not null,
    primary key (department_id, principal_id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_identity_department_member_user on eolent_identity_department_member (tenant_id, principal_id);
