create table if not exists t_user (
    id bigint primary key,
    name varchar(64),
    age int
);

merge into t_user (id, name, age) key(id) values (1, 'alice', 18);
