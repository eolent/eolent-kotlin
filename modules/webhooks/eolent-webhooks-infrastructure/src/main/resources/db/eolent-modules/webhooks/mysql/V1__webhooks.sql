-- MySQL: UUIDs as BINARY(16), instants as DATETIME(6) in UTC, text compared byte by byte (utf8mb4_0900_bin).
-- Webhook subscriptions (hub spec/events.md section 9): tenant subscriptions and host subscriptions share the table under
-- a tenant key (the nil UUID for a host subscription), so the delivery dispatcher reads one table; the API reads always
-- name the tenant key. The signing secret is stored protected with the key ring (v1:<key id>:<data>), never in plain.
create table eolent_webhook_subscription (
    id binary(16) not null primary key,
    tenant_key binary(16) not null,
    url varchar(2000) not null,
    event_types longtext not null,
    active boolean not null,
    secret_protected varchar(1000) not null,
    secret_set_at datetime(6) not null,
    previous_secret_protected varchar(1000) null,
    previous_secret_until datetime(6) null,
    failing_since datetime(6) null,
    -- The delivery in flight, at most one per subscription across instances (taken before the delivery, by a conditional
    -- update), and since when.
    in_flight_delivery_id binary(16) null,
    in_flight_since datetime(6) null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    version integer not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_webhook_subscription_tenant on eolent_webhook_subscription (tenant_key, created_at, id);

-- One delivery per subscription and event: the event as published, its attempts and its state. The unique key makes an
-- outbox redelivery of the event add nothing.
create table eolent_webhook_delivery (
    id binary(16) not null primary key,
    subscription_id binary(16) not null,
    tenant_key binary(16) not null,
    event_id binary(16) not null,
    event_type varchar(200) not null,
    event_json longtext not null,
    status varchar(16) not null,
    attempts integer not null,
    created_at datetime(6) not null,
    first_attempt_at datetime(6) null,
    last_attempt_at datetime(6) null,
    next_attempt_at datetime(6) null,
    last_status integer null,
    last_error varchar(500) null,
    constraint uq_eolent_webhook_delivery unique (subscription_id, event_id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_webhook_delivery_due on eolent_webhook_delivery (status, next_attempt_at);
create index ix_eolent_webhook_delivery_list on eolent_webhook_delivery (tenant_key, created_at, id);
