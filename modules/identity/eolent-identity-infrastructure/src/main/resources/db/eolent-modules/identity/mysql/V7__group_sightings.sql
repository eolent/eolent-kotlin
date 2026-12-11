-- The report of the mapping (hub spec/permissions.md section 2, Checking the mapping): what tokens carried, per name, for
-- the last 90 days. Host-level (no tenant): a group name, a count and a time; no principal, tenant or token. Kinds: group
-- (a group name a token carried), noclaim (a token without the groups claim), external (one row of the external source's
-- mapping, named scope, resource and verb), since (the time recording began).
create table eolent_identity_group_sighting (
    kind varchar(16) not null,
    name varchar(200) not null,
    tokens bigint not null,
    last_seen_at datetime(6) null,
    updated_at datetime(6) not null,
    constraint pk_eolent_identity_group_sighting primary key (kind, name)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_identity_group_sighting_updated on eolent_identity_group_sighting (updated_at);
