package com.smartcloset.workflow.persistence;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.smartcloset.persistence.SqlDialect;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class DatabaseConfiguration {
    /** H2 or PostgreSQL, read from the connection metadata (#297). */
    @Bean
    SqlDialect sqlDialect(DataSource dataSource) {
        return SqlDialect.of(dataSource);
    }

    /** Migrations live in db/migration/{vendor}: h2 for development, tests and the portable package, postgresql in production. */
    @Bean(initMethod = "migrate")
    Flyway workflowMigrations(DataSource dataSource, SqlDialect dialect,
            @Value("${workflow.migration-location:" + SqlDialect.LOCATION + "}") String location, com.smartcloset.processing.ProcessingMigrationBackup backup) {
        return Flyway.configure().dataSource(dataSource).locations(dialect.location(location)).callbacks(backup).load();
    }

    @Bean
    MybatisPlusInterceptor mybatisPlusInterceptor() {
        var interceptor = new MybatisPlusInterceptor();
        var pagination = new PaginationInnerInterceptor();
        pagination.setMaxLimit(100L);
        interceptor.addInnerInterceptor(pagination);
        return interceptor;
    }
}
