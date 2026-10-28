package com.smartcloset.processing;

import com.smartcloset.image.ProcessingException;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import static org.junit.jupiter.api.Assertions.*;

class GlobalModelBudgetTest {
    @Test void concurrentAccountsShareTheSameDurableBudget() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:budget-test;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        var db = new JdbcTemplate(source);
        db.execute("CREATE TABLE model_budget_lock(id INT PRIMARY KEY)");
        db.execute("INSERT INTO model_budget_lock VALUES(1)");
        db.execute("CREATE TABLE model_budget_usage(id VARCHAR(36) PRIMARY KEY, owner_username VARCHAR(80) NOT NULL, feature VARCHAR(30) NOT NULL, model VARCHAR(160), created_at_ms BIGINT NOT NULL)");
        var budget = new GlobalModelBudget(db, new DataSourceTransactionManager(source), 2, 3);
        var accepted = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(8)) {
            var gate = new CountDownLatch(1);
            var tasks = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 8; i++) {
                final int account = i;
                tasks.add(pool.submit(() -> {
                    gate.await();
                    try { budget.reserveAgent("account-" + account, "model", java.util.UUID.randomUUID().toString()); accepted.incrementAndGet(); }
                    catch (ProcessingException e) { assertEquals("GLOBAL_MODEL_BUDGET_EXCEEDED", e.code()); }
                    return null;
                }));
            }
            gate.countDown();
            for (var task : tasks) task.get();
        }
        assertEquals(3, accepted.get());
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM model_budget_usage WHERE feature='BUDGET_AGENT'", Integer.class));
        budget.reserveImage("vision"); budget.reserveImage("generation");
        assertEquals("GLOBAL_MODEL_BUDGET_EXCEEDED", assertThrows(ProcessingException.class, () -> budget.reserveImage("pose")).code());
    }
}
