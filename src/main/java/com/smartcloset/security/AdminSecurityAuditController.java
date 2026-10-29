package com.smartcloset.security;

import com.smartcloset.image.ProcessingException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

/** Security audit time line for administrators inside the app (a temporary entry; the management platform is the formal one). Read-only. */
@org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
@RestController
@RequestMapping("/api/admin/security-audit")
public class AdminSecurityAuditController {
    public record Catalog(Map<String, List<String>> categories, int retentionDays) {}
    private final SecurityAuditQuery audit;
    private final SecurityAuditRetention retention;
    public AdminSecurityAuditController(SecurityAuditQuery audit, SecurityAuditRetention retention) { this.audit = audit; this.retention = retention; }

    @GetMapping public SecurityAuditQuery.Page list(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String category, @RequestParam(required = false) String type, @RequestParam(required = false) String username,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        if (username != null && username.length() > 80 || type != null && !type.matches("^[A-Za-z0-9_]{0,64}$"))
            throw new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "筛选条件不合法。");
        return audit.search(username, category, type, SecurityAuditQuery.range(from, to), Math.max(1, Math.min(page, 100000)), Math.max(1, Math.min(size, 100)));
    }

    @GetMapping("/catalog") public Catalog catalog() { return new Catalog(audit.catalog(), retention.retentionDays()); }
}
