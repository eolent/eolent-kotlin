-- The outbox (hub spec/events.md section 5): one row per event, written in the transaction of the change. Not
-- tenant-scoped as a table; each row carries the tenant of its event.
create table eolent_outbox (
    id uuid primary key,
    type varchar(200) not null,
    tenant_id uuid null,
    json text not null,
    created_at timestamp(6) with time zone not null,
    due_at timestamp(6) with time zone not null,
    attempts integer not null default 0,
    delivered_at timestamp(6) with time zone null,
    dead boolean not null default false,
    last_error varchar(2000) null
);
-- The dispatcher reads waiting rows by due time; pruning reads delivered rows by delivery time.
create index ix_eolent_outbox_due on eolent_outbox (dead, delivered_at, due_at);
create index ix_eolent_outbox_delivered on eolent_outbox (delivered_at);
