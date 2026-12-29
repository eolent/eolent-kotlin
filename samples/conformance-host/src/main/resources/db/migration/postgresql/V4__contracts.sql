create table partner (
    id uuid primary key,
    tenant_id uuid not null,
    name varchar(200) not null,
    etag varchar(64) not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null
);
create index ix_partner_tenant on partner (tenant_id);
create table contract (
    id uuid primary key,
    tenant_id uuid not null,
    number varchar(60) not null,
    title varchar(200) not null,
    code varchar(60),
    partner_id uuid,
    serial_no bigint,
    etag varchar(64) not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null
);
create unique index ux_contract_number on contract (tenant_id, number);
create unique index ux_contract_code on contract (tenant_id, code);
create unique index ux_contract_serial on contract (tenant_id, serial_no);
