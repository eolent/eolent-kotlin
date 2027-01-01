-- The tables of the sales application of the load contract.
create table sales_customer (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    code varchar(20) not null,
    name varchar(50) not null,
    note varchar(200) null,
    referred_by_id binary(16) null,
    seller_id binary(16) null,
    profile json null,
    invoice_total decimal(19, 2) not null,
    version bigint not null,
    is_deleted bit(1) not null default b'0',
    deleted_at datetime(6) null,
    deleted_by binary(16) null,
    constraint uq_sales_customer_code unique (tenant_id, code)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table sales_invoice (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    customer_id binary(16) not null,
    number varchar(30) not null,
    total decimal(12, 2) not null,
    issued_on date not null,
    paid_at datetime(6) null,
    seller_id binary(16) null,
    discount_rate decimal(5, 2) null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table sales_line_number (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    number varchar(30) null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table sales_deal (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    owner_user_id binary(16) null,
    title varchar(100) not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table sales_project (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    owner_user_id binary(16) null,
    title varchar(100) not null,
    version bigint not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table sales_project_note (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    project_id binary(16) not null,
    constraint fk_sales_project_note foreign key (project_id) references sales_project (id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
