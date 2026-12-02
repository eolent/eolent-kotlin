create table widget (
    id uuid primary key,
    tenant_id uuid not null,
    name varchar(200) not null,
    etag varchar(64) not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    lock_version bigint not null
);
create index ix_widget_tenant on widget (tenant_id);
