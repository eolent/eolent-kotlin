-- MySQL: UUIDs as BINARY(16), instants as DATETIME(6) in UTC, text compared byte by byte (utf8mb4_0900_bin).
-- Files on records (hub spec/files.md). A file belongs to a record of another module, named by the record's audit
-- resource type and id (text: no foreign key across modules). The content is in the store under storage_key; the
-- content row says when it was removed, so the cleanup can drop it after the keep time.
create table eolent_files (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    owner_type varchar(200) not null,
    owner_id varchar(200) not null,
    name varchar(255) not null,
    content_type varchar(100) not null,
    size bigint not null,
    checksum varchar(64) not null,
    storage_key varchar(65) not null,
    created_at datetime(6) not null,
    created_by binary(16) null,
    created_by_name varchar(200) null
);
create index ix_eolent_files_owner on eolent_files (tenant_id, owner_type, owner_id, created_at);

create table eolent_file_contents (
    storage_key varchar(65) not null primary key,
    removed_at datetime(6) null
);
create index ix_eolent_file_contents_removed on eolent_file_contents (removed_at);
