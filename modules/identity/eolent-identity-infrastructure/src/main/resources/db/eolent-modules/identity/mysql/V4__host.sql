-- The host side (hub ADR 0011): the operators of the deployment, its host roles, their grants and holders. Bound to no tenant.
create table eolent_identity_host_operator (
    id binary(16) not null primary key,
    issuer varchar(500) not null,
    subject varchar(200) not null,
    display_name varchar(200) null,
    status varchar(16) not null,
    last_seen_at datetime(6) null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    version varchar(64) not null,
    constraint uq_eolent_identity_host_operator_subject unique (issuer, subject)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_identity_host_operator_created on eolent_identity_host_operator (created_at, id);

create table eolent_identity_host_role (
    id binary(16) not null primary key,
    name varchar(100) not null,
    normalized_name varchar(100) not null,
    description varchar(500) null,
    is_administrator boolean not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    version varchar(64) not null,
    constraint uq_eolent_identity_host_role_name unique (normalized_name)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_identity_host_role_created on eolent_identity_host_role (created_at, id);

create table eolent_identity_host_role_grant (
    role_id binary(16) not null,
    permission varchar(200) not null,
    created_at datetime(6) not null,
    primary key (role_id, permission)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table eolent_identity_host_role_assignment (
    operator_id binary(16) not null,
    role_id binary(16) not null,
    created_at datetime(6) not null,
    primary key (operator_id, role_id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_identity_host_role_assignment_role on eolent_identity_host_role_assignment (role_id);
