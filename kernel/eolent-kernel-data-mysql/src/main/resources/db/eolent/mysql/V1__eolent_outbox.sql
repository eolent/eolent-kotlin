-- The outbox (hub spec/events.md section 5): one row per event, written in the transaction of the change. Not
-- tenant-scoped as a table; each row carries the tenant of its event. UUIDs are binary(16), instants datetime(6) in UTC.
create table eolent_outbox (
    id binary(16) not null primary key,
    type varchar(200) not null,
    tenant_id binary(16) null,
    json longtext not null,
    created_at datetime(6) not null,
    due_at datetime(6) not null,
    attempts int not null default 0,
    delivered_at datetime(6) null,
    dead boolean not null default false,
    last_error varchar(2000) null,
    -- The dispatcher reads waiting rows by due time; pruning reads delivered rows by delivery time.
    index ix_eolent_outbox_due (dead, delivered_at, due_at),
    index ix_eolent_outbox_delivered (delivered_at)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
