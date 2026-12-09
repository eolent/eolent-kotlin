-- Webhook subscriptions (hub spec/events.md section 9): tenant subscriptions and host subscriptions share the table under
-- a tenant key (the nil UUID for a host subscription), so the delivery dispatcher reads one table; the API reads always
-- name the tenant key. The signing secret is stored protected with the key ring (v1:<key id>:<data>), never in plain.
create table eolent_webhook_subscription (
    id uuid not null primary key,
    tenant_key uuid not null,
    url varchar(2000) not null,
    event_types text not null,
    active boolean not null,
    secret_protected varchar(1000) not null,
    secret_set_at timestamptz not null,
    previous_secret_protected varchar(1000) null,
    previous_secret_until timestamptz null,
    failing_since timestamptz null,
    -- The delivery in flight, at most one per subscription across instances (taken before the delivery, by a conditional
    -- update), and since when.
    in_flight_delivery_id uuid null,
    in_flight_since timestamptz null,
    created_at timestamptz not null,
    updated_at timestamptz not null,
    version integer not null
);
create index ix_eolent_webhook_subscription_tenant on eolent_webhook_subscription (tenant_key, created_at, id);

-- One delivery per subscription and event: the event as published, its attempts and its state. The unique key makes an
-- outbox redelivery of the event add nothing.
create table eolent_webhook_delivery (
    id uuid not null primary key,
    subscription_id uuid not null,
    tenant_key uuid not null,
    event_id uuid not null,
    event_type varchar(200) not null,
    event_json text not null,
    status varchar(16) not null,
    attempts integer not null,
    created_at timestamptz not null,
    first_attempt_at timestamptz null,
    last_attempt_at timestamptz null,
    next_attempt_at timestamptz null,
    last_status integer null,
    last_error varchar(500) null,
    constraint uq_eolent_webhook_delivery unique (subscription_id, event_id)
);
create index ix_eolent_webhook_delivery_due on eolent_webhook_delivery (status, next_attempt_at);
create index ix_eolent_webhook_delivery_list on eolent_webhook_delivery (tenant_key, created_at, id);
