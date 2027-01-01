-- The Kafka module (hub spec/kafka.md). An event on its way out, or an accepted message on its way to its handlers, kept
-- until that is done; the key of the job entry is the row's id. The topic of an event on its way out is empty; message_key
-- is the event's id (out) or the hash of source and id (in).
create table eolent_kafka_message (
    id uuid not null primary key,
    tenant_key uuid not null,
    inbound boolean not null,
    topic varchar(249) not null,
    message_key varchar(64) not null,
    message_json text not null,
    created_at timestamptz(6) not null,
    failed_at timestamptz(6) null
);
create unique index ux_eolent_kafka_message on eolent_kafka_message (tenant_key, inbound, topic, message_key);
create index ix_eolent_kafka_message_failed on eolent_kafka_message (failed_at);

-- That a source and id were read from a topic for a tenant; it outlives the message, for the configured window.
create table eolent_kafka_claim (
    tenant_key uuid not null,
    topic varchar(249) not null,
    message_hash varchar(64) not null,
    received_at timestamptz(6) not null,
    primary key (tenant_key, topic, message_hash)
);
create index ix_eolent_kafka_claim_received on eolent_kafka_claim (received_at);
