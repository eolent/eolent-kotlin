-- The load of old data (hub spec/load.md). The map says which record each old row became. It is keyed by the SHA-256 of
-- the legacy identifier, so two old keys that differ only in case or in spaces at the end are two rows.
create table eolent_load_map (
    tenant_id uuid not null,
    entity varchar(200) not null,
    legacy_key varchar(64) not null,
    legacy_id varchar(100) not null,
    full_key text,
    new_id uuid not null,
    hash varchar(64) not null,
    version varchar(64),
    state varchar(20) not null,
    counted boolean not null,
    primary key (tenant_id, entity, legacy_key)
);
create index ix_eolent_load_map_record on eolent_load_map (tenant_id, new_id);
create index ix_eolent_load_map_counted on eolent_load_map (tenant_id, entity, counted);

-- The fingerprint of the load key the records were loaded with; one row.
create table eolent_load_key (
    id integer not null,
    fingerprint varchar(64) not null,
    primary key (id)
);

-- What a load says about a record it wrote.
create table eolent_load_mark (
    tenant_id uuid not null,
    entity varchar(200) not null,
    record_id uuid not null,
    code varchar(200) not null,
    field varchar(100) not null,
    primary key (tenant_id, entity, record_id, code, field)
);
create index ix_eolent_load_mark_record on eolent_load_mark (tenant_id, record_id);

-- Old records whose new record was erased: never loaded again.
create table eolent_load_tombstone (
    tenant_id uuid not null,
    entity varchar(200) not null,
    legacy_key varchar(64) not null,
    primary key (tenant_id, entity, legacy_key)
);
