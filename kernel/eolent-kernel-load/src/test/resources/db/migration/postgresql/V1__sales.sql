-- The tables of the sales application of the load contract.
create table sales_customer (
    id uuid not null primary key,
    tenant_id uuid not null,
    code varchar(20) not null,
    name varchar(50) not null,
    note varchar(200) null,
    referred_by_id uuid null,
    seller_id uuid null,
    profile jsonb null,
    invoice_total decimal(19, 2) not null,
    version bigint not null,
    is_deleted boolean not null default false,
    deleted_at timestamptz null,
    deleted_by uuid null,
    constraint uq_sales_customer_code unique (tenant_id, code)
);

create table sales_invoice (
    id uuid not null primary key,
    tenant_id uuid not null,
    customer_id uuid not null,
    number varchar(30) not null,
    total decimal(12, 2) not null,
    issued_on date not null,
    paid_at timestamptz null,
    seller_id uuid null,
    discount_rate decimal(5, 2) null
);

create table sales_line_number (
    id uuid not null primary key,
    tenant_id uuid not null,
    number varchar(30) null
);

create table sales_deal (
    id uuid not null primary key,
    tenant_id uuid not null,
    owner_user_id uuid null,
    title varchar(100) not null
);

create table sales_project (
    id uuid not null primary key,
    tenant_id uuid not null,
    owner_user_id uuid null,
    title varchar(100) not null,
    version bigint not null
);

create table sales_project_note (
    id uuid not null primary key,
    tenant_id uuid not null,
    project_id uuid not null,
    constraint fk_sales_project_note foreign key (project_id) references sales_project (id)
);
