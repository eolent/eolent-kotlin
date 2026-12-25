-- MySQL: UUIDs as BINARY(16), text compared byte by byte (utf8mb4_0900_bin).
-- Copies and attachments (hub ADR 0032, spec/mail.md sections 1 and 4). `recipients` stays the `to` list; the copies are
-- lists of their own, and the files of a message are rows of their own, so that the dispatcher reads a message without
-- reading its content. When a message ends, its copies and its files are erased with the rest of its content.
alter table eolent_mail_message add column cc_recipients longtext null;
alter table eolent_mail_message add column bcc_recipients longtext null;
alter table eolent_mail_message add column attachment_count integer not null default 0;
create table eolent_mail_attachment (
    message_id binary(16) not null,
    position integer not null,
    file_name varchar(255) not null,
    content_type varchar(255) not null,
    content longblob not null,
    primary key (message_id, position),
    constraint fk_eolent_mail_attachment_message foreign key (message_id) references eolent_mail_message (id) on delete cascade
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
