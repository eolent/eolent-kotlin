-- The tenants of the deployment (hub spec/tenancy.md section 1). Not tenant-scoped.
create table eolent_tenant (
    id uuid primary key,
    slug varchar(63) not null,
    name varchar(200) not null,
    status varchar(16) not null,
    suspended_at timestamp(6) with time zone null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    version varchar(64) not null,
    constraint uq_eolent_tenant_slug unique (slug)
);
create index ix_eolent_tenant_created on eolent_tenant (created_at, id);

-- Slugs that renames gave up, held for a cooldown.
create table eolent_tenant_released_slug (
    slug varchar(63) primary key,
    tenant_id uuid not null,
    released_at timestamp(6) with time zone not null
);

-- The first administrator of a new tenant, until the identity module takes the address over.
create table eolent_tenant_pending_administrator (
    tenant_id uuid primary key,
    email varchar(254) not null,
    created_at timestamp(6) with time zone not null
);
