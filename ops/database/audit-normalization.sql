-- Read-only audit of functional dependencies implied by validated non-null FKs
-- to declared candidate keys. Each row is a non-superkey determinant.
-- Execute on disposable PostgreSQL schemas; results describe metadata only.
WITH relations AS (
    SELECT c.oid, n.nspname AS schema_name, c.relname AS relation_name
    FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
    WHERE c.relkind IN ('r','p') AND n.nspname NOT IN ('information_schema','pg_catalog')
      AND n.nspname NOT LIKE 'pg_%' AND c.relname <> 'flyway_schema_history'
), declared_keys AS (
    SELECT k.conrelid AS relation_id, k.conkey AS columns
    FROM pg_constraint k JOIN relations r ON r.oid=k.conrelid
    WHERE k.contype IN ('p','u') AND k.convalidated
      AND NOT EXISTS (
          SELECT 1 FROM unnest(k.conkey) AS key_column(attnum)
          JOIN pg_attribute a ON a.attrelid=k.conrelid AND a.attnum=key_column.attnum
          WHERE NOT a.attnotnull
      )
), candidate_keys AS (
    SELECT k.relation_id,k.columns FROM declared_keys k
    WHERE NOT EXISTS (SELECT 1 FROM declared_keys smaller
        WHERE smaller.relation_id=k.relation_id AND smaller.columns <@ k.columns
          AND cardinality(smaller.columns)<cardinality(k.columns))
), valid_foreign_keys AS (
    SELECT fk.* FROM pg_constraint fk JOIN relations r ON r.oid=fk.conrelid
    WHERE fk.contype='f' AND fk.convalidated
      AND NOT EXISTS (
          SELECT 1 FROM unnest(fk.conkey) AS local_column(attnum)
          JOIN pg_attribute a ON a.attrelid=fk.conrelid AND a.attnum=local_column.attnum
          WHERE NOT a.attnotnull
      )
), dependencies AS (
    SELECT f.conrelid AS relation_id,
           ARRAY(SELECT local_column FROM unnest(f.conkey,f.confkey) AS pairs(local_column,remote_column)
                 WHERE remote_column=ANY(k.columns) ORDER BY local_column) AS determinant,
           ARRAY(SELECT local_column FROM unnest(f.conkey,f.confkey) AS pairs(local_column,remote_column)
                 WHERE NOT (remote_column=ANY(k.columns)) ORDER BY local_column) AS dependent
    FROM valid_foreign_keys f JOIN candidate_keys k ON k.relation_id=f.confrelid
    WHERE k.columns <@ f.confkey AND cardinality(k.columns)<cardinality(f.confkey)
), non_superkey_dependencies AS (
    SELECT DISTINCT d.relation_id,d.determinant,d.dependent FROM dependencies d
    WHERE cardinality(d.dependent)>0
      AND NOT EXISTS (SELECT 1 FROM candidate_keys k
          WHERE k.relation_id=d.relation_id AND k.columns <@ d.determinant)
)
SELECT r.schema_name || '.' || r.relation_name AS relation_name,
       ARRAY(SELECT a.attname::text FROM pg_attribute a
             WHERE a.attrelid=r.oid AND a.attnum=ANY(d.determinant) ORDER BY a.attname) AS determinant,
       ARRAY(SELECT a.attname::text FROM pg_attribute a
             WHERE a.attrelid=r.oid AND a.attnum=ANY(d.dependent) ORDER BY a.attname) AS dependent
FROM non_superkey_dependencies d JOIN relations r ON r.oid=d.relation_id
ORDER BY relation_name,determinant,dependent;
