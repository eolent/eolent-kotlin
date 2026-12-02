-- Every id of both logs, with the tenant whose log has it (null: the host log). Its primary key decides which log an id
-- belongs to, also when two deliveries race: the two logs are two tables, and the key of one does not see the other.
create table eolent_audit_entry_id (
    id binary(16) not null primary key,
    tenant_id binary(16) null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
insert into eolent_audit_entry_id (id, tenant_id) select id, tenant_id from eolent_audit_entry;
-- An id that an earlier version let into both logs stays the tenant's: the host entry keeps its row, but no claim.
insert into eolent_audit_entry_id (id, tenant_id)
    select h.id, null from eolent_audit_host_entry h where not exists (select 1 from eolent_audit_entry e where e.id = h.id);
