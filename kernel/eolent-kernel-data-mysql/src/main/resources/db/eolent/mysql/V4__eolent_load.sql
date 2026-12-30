-- The load of old data (hub spec/load.md). The map says which record each old row became. It is keyed by the SHA-256 of
-- the legacy identifier, so two old keys that differ only in case or in spaces at the end are two rows.
create table eolent_load_map (
    tenant_id binary(16) not null,
    entity varchar(200) not null,
    legacy_key varchar(64) not null,
    legacy_id varchar(100) not null,
    full_key longtext,
    new_id binary(16) not null,
    hash varchar(64) not null,
    version varchar(64),
    state varchar(20) not null,
    counted bit(1) not null,
    primary key (tenant_id, entity, legacy_key),
    index ix_eolent_load_map_record (tenant_id, new_id),
    index ix_eolent_load_map_counted (tenant_id, entity, counted)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

-- The fingerprint of the load key the records were loaded with; one row.
create table eolent_load_key (
    id int not null,
    fingerprint varchar(64) not null,
    primary key (id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

-- What a load says about a record it wrote.
create table eolent_load_mark (
    tenant_id binary(16) not null,
    entity varchar(200) not null,
    record_id binary(16) not null,
    code varchar(200) not null,
    field varchar(100) not null,
    primary key (tenant_id, entity, record_id, code, field),
    index ix_eolent_load_mark_record (tenant_id, record_id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

-- Old records whose new record was erased: never loaded again.
create table eolent_load_tombstone (
    tenant_id binary(16) not null,
    entity varchar(200) not null,
    legacy_key varchar(64) not null,
    primary key (tenant_id, entity, legacy_key)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
