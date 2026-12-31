-- Where the load from one old system stands in a tenant: what its last run did, what the last check found and whether it
-- is closed (hub spec/load.md sections 9.5 and 12). No personal data.
create table eolent_load_state (
    tenant_id binary(16) not null,
    source varchar(100) not null,
    run int not null,
    finished bit(1) not null,
    checked_run int,
    checked_mapping varchar(64),
    passed bit(1) not null,
    closed bit(1) not null,
    outcome longtext,
    primary key (tenant_id, source)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

-- What the last run said about an old row; the next run of the source replaces these lines. The legacy identifier can be
-- personal data. An erasure removes the lines of the record it erases. A row that has no record, such as a rejected one,
-- is not reached by any erasure: its line stays until the next run, also after close, because check reads it.
create table eolent_load_line (
    tenant_id binary(16) not null,
    source varchar(100) not null,
    number int not null,
    kind varchar(20) not null,
    entity varchar(200) not null,
    legacy_key varchar(64) not null,
    legacy_id varchar(100) not null,
    field varchar(200) not null,
    code varchar(200) not null,
    primary key (tenant_id, source, number),
    index ix_eolent_load_line_row (tenant_id, entity, legacy_key)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
