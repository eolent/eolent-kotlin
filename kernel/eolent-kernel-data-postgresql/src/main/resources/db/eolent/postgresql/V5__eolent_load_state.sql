-- Where the load from one old system stands in a tenant: what its last run did, what the last check found and whether it
-- is closed (hub spec/load.md sections 9.5 and 12). No personal data.
create table eolent_load_state (
    tenant_id uuid not null,
    source varchar(100) not null,
    run integer not null,
    finished boolean not null,
    checked_run integer,
    checked_mapping varchar(64),
    passed boolean not null,
    closed boolean not null,
    outcome text,
    primary key (tenant_id, source)
);

-- What the last run said about an old row; the next run of the source replaces these lines. The legacy identifier can be
-- personal data. An erasure removes the lines of the record it erases. A row that has no record, such as a rejected one,
-- is not reached by any erasure: its line stays until the next run, also after close, because check reads it.
create table eolent_load_line (
    tenant_id uuid not null,
    source varchar(100) not null,
    number integer not null,
    kind varchar(20) not null,
    entity varchar(200) not null,
    legacy_key varchar(64) not null,
    legacy_id varchar(100) not null,
    field varchar(200) not null,
    code varchar(200) not null,
    primary key (tenant_id, source, number)
);
create index ix_eolent_load_line_row on eolent_load_line (tenant_id, entity, legacy_key);
