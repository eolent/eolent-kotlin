create table eolent_smoke (id binary(16) primary key, label varchar(20) not null) default charset=utf8mb4 collate=utf8mb4_0900_bin;
insert into eolent_smoke (id, label) values (unhex('01900000000070008000000000000001'), 'ok');
