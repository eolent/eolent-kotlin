create table register (
    id uuid primary key,
    tenant_id uuid not null,
    title varchar(200) not null,
    number varchar(60),
    department_id uuid,
    etag varchar(64) not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    lock_version bigint not null
);
create index ix_register_tenant on register (tenant_id);
create index ix_register_department_id on register (tenant_id, department_id);
create unique index ux_register_number on register (tenant_id, number);
create table ticket (
    id uuid primary key,
    tenant_id uuid not null,
    title varchar(200) not null,
    owner_user_id uuid,
    etag varchar(64) not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    lock_version bigint not null
);
create index ix_ticket_tenant on ticket (tenant_id);
create index ix_ticket_owner_user_id on ticket (tenant_id, owner_user_id);
