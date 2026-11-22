package com.smartcloset.processing;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.security.ClosetIdentity;
import com.smartcloset.security.QuotaPolicy;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Durable reservations live in model_budget_usage (kept apart from model_usage statistics), serialized across instances. limit <= 0 disables the cap. */
@Service
public class GlobalModelBudget {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final int imageLimit, agentLimit;

    public GlobalModelBudget(JdbcTemplate db, PlatformTransactionManager manager,
            @Value("${closet.model-budget.image-daily-limit:500}") int imageLimit,
            @Value("${closet.model-budget.agent-daily-limit:2000}") int agentLimit) {
        this.db = db; this.tx = new TransactionTemplate(manager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.imageLimit = imageLimit; this.agentLimit = agentLimit;
    }

    // Management calls (e.g. pose extraction from the admin platform) have no 鱼搭 account and are recorded as _system.
    public void reserveImage(String model) { reserve("BUDGET_IMAGE", ClosetIdentity.accountUsername(), model, UUID.randomUUID().toString()); }
    public void reserveAgent(String owner, String model, String permit) { reserve("BUDGET_AGENT", owner, model, permit); }
    public void checkAgent() { check("BUDGET_AGENT", agentLimit); }

    private void check(String feature, int limit) {
        if (limit <= 0) return;
        long start = QuotaPolicy.today().atStartOfDay(QuotaPolicy.ZONE).toInstant().toEpochMilli();
        long end = QuotaPolicy.today().plusDays(1).atStartOfDay(QuotaPolicy.ZONE).toInstant().toEpochMilli();
        int count = db.queryForObject("SELECT COUNT(*) FROM model_budget_usage WHERE feature=? AND created_at_ms>=? AND created_at_ms<?", Integer.class, feature, start, end);
        if (count >= limit) {
            LoggerFactory.getLogger(getClass()).warn("Global model daily budget exhausted: {}", feature);
            throw new ProcessingException(HttpStatus.TOO_MANY_REQUESTS, "GLOBAL_MODEL_BUDGET_EXCEEDED", "全站今日模型调用额度已用完，请明天再试。");
        }
    }

    private void reserve(String feature, String owner, String model, String id) {
        tx.executeWithoutResult(status -> {
            db.queryForObject("SELECT id FROM model_budget_lock WHERE id=1 FOR UPDATE", Integer.class);
            // A repeated permit dispatch must not consume twice.
            if (db.queryForObject("SELECT COUNT(*) FROM model_budget_usage WHERE id=?", Integer.class, id) > 0) return;
            check(feature, feature.equals("BUDGET_AGENT") ? agentLimit : imageLimit);
            // Unknown/failed requests stay charged: a provider may have billed after receiving them.
            db.update("INSERT INTO model_budget_usage(id,owner_username,feature,model,created_at_ms) VALUES(?,?,?,?,?)",
                id, owner == null ? "_system" : owner, feature, model, System.currentTimeMillis());
        });
    }
}
