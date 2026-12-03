-- The stored values of the settings modules declare (hub module schema `settings`): one row per setting and level. The
-- tenant and the user of a level that has none are the nil UUID, so the primary key covers every level.
create table eolent_setting (
    name varchar(200) not null,
    level varchar(16) not null,
    tenant_id binary(16) not null,
    user_id binary(16) not null,
    value_json text not null,
    updated_at datetime(6) not null,
    primary key (name, level, tenant_id, user_id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
