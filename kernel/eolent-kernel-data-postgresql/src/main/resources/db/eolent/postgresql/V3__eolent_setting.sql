-- The stored values of the settings modules declare (hub module schema `settings`): one row per setting and level. The
-- tenant and the user of a level that has none are the nil UUID, so the primary key covers every level.
create table eolent_setting (
    name varchar(200) not null,
    level varchar(16) not null,
    tenant_id uuid not null,
    user_id uuid not null,
    value_json text not null,
    updated_at timestamp(6) with time zone not null,
    primary key (name, level, tenant_id, user_id)
);
