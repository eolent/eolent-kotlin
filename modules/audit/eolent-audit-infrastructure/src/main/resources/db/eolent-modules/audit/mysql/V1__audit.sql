-- The audit log of the tenants (hub spec/audit.md): written only from the audit events, never changed. The filterable
-- fields are columns; the entry is kept whole, exactly as its event carried it.
create table eolent_audit_entry (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    occurred_at datetime(6) not null,
    actor_type varchar(16) not null,
    actor_id binary(16) null,
    on_behalf_of_id binary(16) null,
    kind varchar(16) not null,
    outcome varchar(16) not null,
    operation varchar(200) null,
    resource_type varchar(200) null,
    resource_id varchar(200) null,
    trace_id varchar(64) not null,
    entry longtext not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_audit_entry_tenant on eolent_audit_entry (tenant_id, occurred_at, id);
create index ix_eolent_audit_entry_trace on eolent_audit_entry (tenant_id, trace_id);

-- Entries with no tenant (host entries), which only host operators read.
create table eolent_audit_host_entry (
    id binary(16) not null primary key,
    occurred_at datetime(6) not null,
    actor_type varchar(16) not null,
    actor_id binary(16) null,
    on_behalf_of_id binary(16) null,
    kind varchar(16) not null,
    outcome varchar(16) not null,
    operation varchar(200) null,
    resource_type varchar(200) null,
    resource_id varchar(200) null,
    trace_id varchar(64) not null,
    entry longtext not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_audit_host_entry_time on eolent_audit_host_entry (occurred_at, id);
