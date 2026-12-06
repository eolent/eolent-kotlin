-- Host roles from groups (hub spec/permissions.md section 2): only the tokens of host operators give them. Like V5 for
-- the tenants: where an assignment came from, and the last reconciled token of an operator.
alter table eolent_identity_host_role_assignment add column by_hand boolean not null default true;
alter table eolent_identity_host_role_assignment add column from_groups boolean not null default false;
alter table eolent_identity_host_operator add column group_roles text null;
alter table eolent_identity_host_operator add column groups_issued_at bigint null;
