create table note (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    code varchar(60) not null,
    title varchar(200) not null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    is_deleted bit(1) not null default b'0',
    deleted_at datetime(6),
    deleted_by binary(16),
    index ix_note_tenant (tenant_id, is_deleted, deleted_at),
    unique index ux_note_code (tenant_id, code)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create table stamp (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    title varchar(200) not null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    index ix_stamp_tenant (tenant_id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
