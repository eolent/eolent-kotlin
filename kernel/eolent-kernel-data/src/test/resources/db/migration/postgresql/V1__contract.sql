create table contract_note (
    id uuid primary key,
    tenant_id uuid not null,
    title varchar(200) not null,
    code varchar(50) not null,
    created_at timestamp(6) with time zone not null,
    version bigint not null,
    constraint uq_contract_note_tenant_code unique (tenant_id, code)
);
create index ix_contract_note_tenant on contract_note (tenant_id);

create table contract_label (
    id uuid primary key,
    name varchar(100) not null
);

create table contract_card (
    id uuid primary key,
    tenant_id uuid not null
);
create table contract_card_more (
    card_id uuid primary key,
    number varchar(50) not null
);
create table contract_card_tag (
    card_id uuid not null,
    tag varchar(50) not null
);
