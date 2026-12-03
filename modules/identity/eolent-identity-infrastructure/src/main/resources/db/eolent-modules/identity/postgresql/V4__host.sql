-- The host side (hub ADR 0011): the operators of the deployment, its host roles, their grants and holders. Bound to no tenant.
create table eolent_identity_host_operator (
    id uuid not null primary key,
    issuer varchar(500) not null,
    subject varchar(200) not null,
    display_name varchar(200) null,
    status varchar(16) not null,
    last_seen_at timestamp(6) with time zone null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    version varchar(64) not null,
    constraint uq_eolent_identity_host_operator_subject unique (issuer, subject)
);
create index ix_eolent_identity_host_operator_created on eolent_identity_host_operator (created_at, id);

create table eolent_identity_host_role (
    id uuid not null primary key,
    name varchar(100) not null,
    normalized_name varchar(100) not null,
    description varchar(500) null,
    is_administrator boolean not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    version varchar(64) not null,
    constraint uq_eolent_identity_host_role_name unique (normalized_name)
);
create index ix_eolent_identity_host_role_created on eolent_identity_host_role (created_at, id);

create table eolent_identity_host_role_grant (
    role_id uuid not null,
    permission varchar(200) not null,
    created_at timestamp(6) with time zone not null,
    primary key (role_id, permission)
);

create table eolent_identity_host_role_assignment (
    operator_id uuid not null,
    role_id uuid not null,
    created_at timestamp(6) with time zone not null,
    primary key (operator_id, role_id)
);
create index ix_eolent_identity_host_role_assignment_role on eolent_identity_host_role_assignment (role_id);
