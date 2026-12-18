package com.nexa.api.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Catalog-only evidence for FK-implied functional dependencies. */
public final class NormalizationAudit {
    private NormalizationAudit() {}

    public static void verify(JdbcTemplate administrator, String databaseKind, Set<String> normalizedRelations)
            throws IOException {
        List<Map<String, Object>> findings = administrator.queryForList(
                Files.readString(Path.of("ops/database/audit-normalization.sql")));
        Set<String> violatingRelations = findings.stream().map(row -> row.get("relation_name").toString())
                .collect(Collectors.toSet());
        assertThat(violatingRelations).doesNotContainAnyElementsOf(normalizedRelations);
        int relationCount = administrator.queryForObject("""
                SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                WHERE c.relkind IN ('r','p') AND n.nspname NOT IN ('information_schema','pg_catalog')
                  AND n.nspname NOT LIKE 'pg_%' AND c.relname <> 'flyway_schema_history'
                """, Integer.class);
        System.out.printf("NORMALIZATION AUDIT %s: relations=%d, violatingRelations=%d, dependencies=%d%n",
                databaseKind, relationCount, violatingRelations.size(), findings.size());
    }
}
