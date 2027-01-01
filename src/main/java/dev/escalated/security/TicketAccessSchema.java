package dev.escalated.security;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.hibernate.boot.Metadata;
import org.hibernate.boot.model.relational.QualifiedTableName;
import org.hibernate.boot.model.relational.SqlStringGenerationContext;
import org.hibernate.boot.spi.BootstrapContext;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.integrator.spi.Integrator;
import org.hibernate.mapping.FilterConfiguration;

/**
 * Names the tables in the ticket access filters as Hibernate names them everywhere else, with
 * {@code hibernate.default_schema} or {@code default_catalog} in front. Hibernate copies a filter's
 * condition into its SQL as written. Registered in {@code META-INF/services}.
 */
public class TicketAccessSchema implements Integrator {

    private static final String FILTER = "escalatedTicketAccess";
    private static final Pattern TABLE = Pattern.compile("(?<= from )escalated_\\w+");

    @Override
    public void integrate(Metadata metadata, BootstrapContext bootstrap, SessionFactoryImplementor factory) {
        SqlStringGenerationContext names = factory.getSqlStringGenerationContext();
        if (names.getDefaultSchema() == null && names.getDefaultCatalog() == null) {
            return;
        }
        metadata.getEntityBindings().forEach(entity -> qualify(entity.getFilters(), names, factory));
        metadata.getCollectionBindings().forEach(collection -> {
            qualify(collection.getFilters(), names, factory);
            qualify(collection.getManyToManyFilters(), names, factory);
        });
    }

    private static void qualify(List<FilterConfiguration> filters, SqlStringGenerationContext names,
                                SessionFactoryImplementor factory) {
        filters.replaceAll(filter -> {
            if (!FILTER.equals(filter.getName())) {
                return filter;
            }
            Map<String, String> aliases = new HashMap<>();
            filter.getAliasTableMap(factory).forEach((alias, table) -> aliases.put(alias, table(table, names)));
            return new FilterConfiguration(filter.getName(), qualify(filter.getCondition(), names),
                    filter.useAutoAliasInjection(), aliases, Map.of(), null);
        });
    }

    /** {@code sql} with the schema in front of every Escalated table after a {@code from}. */
    static String qualify(String sql, SqlStringGenerationContext names) {
        return TABLE.matcher(sql).replaceAll(table ->
                java.util.regex.Matcher.quoteReplacement(table(table.group(), names)));
    }

    private static String table(String name, SqlStringGenerationContext names) {
        return names.format(new QualifiedTableName(null, null, names.toIdentifier(name)));
    }
}
