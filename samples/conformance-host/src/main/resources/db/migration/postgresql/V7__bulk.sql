-- The category "many rows" (hub spec/many-rows.md): the property that change-many gives several records, and on a note the
-- value the module's rule keeps.
alter table note add column label varchar(60);
alter table stamp add column label varchar(60);
alter table ticket add column label varchar(60);
-- A note needs no code: the fixtures of the category make notes with a title only.
alter table note alter column code drop not null;
