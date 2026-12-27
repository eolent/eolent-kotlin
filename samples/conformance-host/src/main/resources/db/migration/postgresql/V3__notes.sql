create table note (
    id uuid primary key,
    tenant_id uuid not null,
    code varchar(60) not null,
    title varchar(200) not null,
    etag varchar(64) not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    lock_version bigint not null,
    is_deleted boolean not null default false,
    deleted_at timestamp(6) with time zone,
    deleted_by uuid
);
create index ix_note_tenant on note (tenant_id, is_deleted, deleted_at);
create unique index ux_note_code on note (tenant_id, code);
create table stamp (
    id uuid primary key,
    tenant_id uuid not null,
    title varchar(200) not null,
    etag varchar(64) not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    lock_version bigint not null
);
create index ix_stamp_tenant on stamp (tenant_id);
