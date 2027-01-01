-- Public pictures (hub spec/files.md section 8): the address of the published copy of a file. The content row of the
-- copy is in eolent_file_contents, like that of a file.
create table eolent_public_images (
    token varchar(32) not null primary key,
    tenant_id binary(16) not null,
    file_id binary(16) not null,
    owner_type varchar(200) not null,
    owner_id varchar(200) not null,
    storage_key varchar(65) not null,
    content_type varchar(100) not null,
    size bigint not null
);
create unique index ux_eolent_public_images_file on eolent_public_images (file_id);
