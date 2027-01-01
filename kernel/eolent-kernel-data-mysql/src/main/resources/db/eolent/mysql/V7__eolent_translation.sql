-- The texts of records in the content languages other than the main one (hub spec/content-languages.md): one row per
-- record, language and property. The plain column of the record holds the main language.
create table eolent_translation (
    tenant_id binary(16) not null,
    entity varchar(128) not null,
    record_id binary(16) not null,
    language varchar(35) not null,
    property varchar(64) not null,
    value mediumtext not null,
    primary key (tenant_id, entity, record_id, language, property)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
