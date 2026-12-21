-- Testcontainers only. A fresh database gets one cohort, or rolls the entire transaction back.
CREATE SCHEMA synthetic;
CREATE TABLE synthetic.run(seed int, issuer text, anchor timestamptz, blocks int, days int);
CREATE FUNCTION synthetic.key(prefix text, n int) RETURNS uuid LANGUAGE sql IMMUTABLE AS
$$ SELECT md5('20261221:' || prefix || ':' || n)::uuid $$;
CREATE TABLE synthetic.person(n int PRIMARY KEY, tasks int, devices int);
CREATE TABLE synthetic.member(t int, n int, pos int, PRIMARY KEY(t,n));
