-- MySQL: UUIDs as BINARY(16), instants as DATETIME(6) in UTC, text compared byte by byte (utf8mb4_0900_bin).
-- The Kafka module (hub spec/kafka.md). An event on its way out, or an accepted message on its way to its handlers, kept
-- until that is done; the key of the job entry is the row's id. The topic of an event on its way out is empty; message_key
-- is the event's id (out) or the hash of source and id (in).
create table eolent_kafka_message (
    id binary(16) not null primary key,
    tenant_key binary(16) not null,
    inbound boolean not null,
    topic varchar(249) not null,
    message_key varchar(64) not null,
    message_json longtext not null,
    created_at datetime(6) not null,
    failed_at datetime(6) null,
    constraint ux_eolent_kafka_message unique (tenant_key, inbound, topic, message_key)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_kafka_message_failed on eolent_kafka_message (failed_at);

-- That a source and id were read from a topic for a tenant; it outlives the message, for the configured window.
create table eolent_kafka_claim (
    tenant_key binary(16) not null,
    topic varchar(249) not null,
    message_hash varchar(64) not null,
    received_at datetime(6) not null,
    primary key (tenant_key, topic, message_hash)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_kafka_claim_received on eolent_kafka_claim (received_at);
