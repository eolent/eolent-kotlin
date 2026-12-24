-- MySQL: UUIDs as BINARY(16), instants as DATETIME(6) in UTC, text compared byte by byte (utf8mb4_0900_bin).
-- Queued e-mail (hub spec/mail.md sections 3 and 4): tenant and host messages share the table under a tenant key (the nil
-- UUID for the host), because the dispatcher reads them across tenants. When a message ends, its recipients, subject and
-- bodies are erased: what stays is the key, the status and the reason, so a key still blocks a repeat for the retention.
create table eolent_mail_message (
    id binary(16) not null primary key,
    tenant_key binary(16) not null,
    message_key varchar(255) not null,
    recipients longtext null,
    subject varchar(255) null,
    body_text longtext null,
    body_html longtext null,
    reply_to varchar(254) null,
    status varchar(16) not null,
    attempts integer not null,
    recipient_count integer not null,
    created_at datetime(6) not null,
    next_attempt_at datetime(6) not null,
    held_until datetime(6) null,
    ended_at datetime(6) null,
    last_reason varchar(40) null,
    constraint uq_eolent_mail_message_key unique (tenant_key, message_key)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_mail_message_due on eolent_mail_message (status, next_attempt_at);
create index ix_eolent_mail_message_ended on eolent_mail_message (ended_at);
