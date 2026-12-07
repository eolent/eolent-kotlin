-- Assignments from groups (hub spec/permissions.md section 2, ADR 0016). One row per principal and role, as before, with
-- where it came from: given by hand (the API, the seed, the first administrator) and/or from the groups of a token.
alter table eolent_identity_role_assignment add column by_hand boolean not null default true;
alter table eolent_identity_role_assignment add column from_groups boolean not null default false;
-- The roles the groups of the last reconciled token called for (sorted, JSON), and that token's iat in seconds: a token
-- with the same or an earlier iat never changes the assignments.
alter table eolent_identity_principal add column group_roles text null;
alter table eolent_identity_principal add column groups_issued_at bigint null;
