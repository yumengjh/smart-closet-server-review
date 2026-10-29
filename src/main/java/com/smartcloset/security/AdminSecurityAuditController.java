package com.smartcloset.security;

import com.smartcloset.image.ProcessingException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Security audit time line for administrators inside the app (a temporary entry; the management platform is the formal one). Read-only. */
@org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
@RestController
@RequestMapping("/api/admin/security-audit")
public class AdminSecurityAuditController {
    public record Catalog(Map<String, List<String>> categories, int retentionDays) {}
    private final SecurityAuditQuery audit;
    private final SecurityAuditRetention retention;
    private final AuditDigest digests;
    private final AccountEvents events;
    public AdminSecurityAuditController(SecurityAuditQuery audit, SecurityAuditRetention retention, AuditDigest digests, AccountEvents events) {
        this.audit = audit; this.retention = retention; this.digests = digests; this.events = events;
    }

    private static void check(String username, String type) {
        if (username != null && username.length() > 80 || type != null && !type.matches("^[A-Za-z0-9_]{0,64}$"))
            throw new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "筛选条件不合法。");
    }

    @GetMapping public SecurityAuditQuery.Page list(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String category, @RequestParam(required = false) String type, @RequestParam(required = false) String username,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        check(username, type);
        return audit.search(username, category, type, SecurityAuditQuery.range(from, to), Math.max(1, Math.min(page, 100000)), Math.max(1, Math.min(size, 100)));
    }

    @GetMapping("/catalog") public Catalog catalog() { return new Catalog(audit.catalog(), retention.retentionDays()); }

    /** Same filters as the list; at most {@value SecurityAuditCsv#MAX_ROWS} newest rows, {@code X-Export-Truncated: true} when there were more. */
    @GetMapping("/export") public ResponseEntity<byte[]> export(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String category, @RequestParam(required = false) String type, @RequestParam(required = false) String username) {
        check(username, type);
        var page = audit.search(username, category, type, SecurityAuditQuery.range(from, to), 1, SecurityAuditCsv.MAX_ROWS + 1);
        boolean truncated = page.items().size() > SecurityAuditCsv.MAX_ROWS;
        var rows = truncated ? page.items().subList(0, SecurityAuditCsv.MAX_ROWS) : page.items();
        String admin = ClosetIdentity.username();
        events.record(admin, admin, "AUDIT_EXPORTED", "rows=" + rows.size() + (truncated ? ",truncated=true" : "") + (category == null ? "" : ",category=" + category) + (type == null ? "" : ",type=" + type));
        return ResponseEntity.ok().header("Cache-Control", "no-store").header("X-Export-Truncated", Boolean.toString(truncated))
                .header("Content-Disposition", "attachment; filename=\"security-audit-" + QuotaPolicy.today() + ".csv\"")
                .contentType(org.springframework.http.MediaType.parseMediaType("text/csv;charset=UTF-8")).body(SecurityAuditCsv.render(rows));
    }

    /** Seals any completed day that is still open, then checks the whole chain against the stored rows. */
    @GetMapping("/integrity") public AuditDigest.Report integrity() {
        digests.seal(QuotaPolicy.today());
        return digests.verify(QuotaPolicy.today());
    }
}
