package com.smartcloset.workflow;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.security.ClosetOwnership;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Issue #174: batch re-recognition survives a restart (the table of V43), resumes, and is cleaned after the retention. */
class BatchRecognizePersistenceTest {
    JdbcTemplate db;
    WorkflowService workflows = mock(WorkflowService.class);
    ClosetOwnership ownership = mock(ClosetOwnership.class);
    final List<BatchRecognize> started = new ArrayList<>();

    @BeforeEach void database() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:batch-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        db = new JdbcTemplate(source);
        db.execute("CREATE TABLE closet_user(username VARCHAR(80) PRIMARY KEY, role VARCHAR(20), enabled INTEGER)");
        db.execute("CREATE TABLE workflow_job(id VARCHAR(36) PRIMARY KEY, status VARCHAR(32))");
        db.execute("INSERT INTO closet_user VALUES('mia','USER',1)");
        db.execute("INSERT INTO closet_user VALUES('gone','USER',0)");
        var script = Files.readString(Path.of("src/main/resources/db/migration/h2/V43__batch_recognize_run.sql")).replaceAll("(?m)^--.*$", "");
        for (var statement : script.split(";")) if (!statement.isBlank()) db.execute(statement.strip());
        signIn("mia");
    }
    @AfterEach void clean() { SecurityContextHolder.clearContext(); started.forEach(BatchRecognize::close); }

    void signIn(String user) { SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(user, "x", List.of())); }
    /** A fresh service on the same database is what a restart looks like. */
    BatchRecognize boot(Duration retention) {
        var service = new BatchRecognize(workflows, ownership, db, retention, Duration.ofHours(1));
        service.recover(); started.add(service); return service;
    }
    Workflow.Job job() { var job = mock(Workflow.Job.class); when(job.id()).thenReturn(UUID.randomUUID()); return job; }
    BatchRecognize.View finished(BatchRecognize batches, String id) throws Exception {
        for (int i = 0; i < 100; i++) { var view = batches.get(id).orElseThrow(); if (view.finished()) return view; TimeUnit.MILLISECONDS.sleep(50); }
        fail("batch did not finish"); return null;
    }

    @Test void listProgressAndTheKeySurviveARestart() throws Exception {
        var key = UUID.randomUUID(); var a = UUID.randomUUID(); var b = UUID.randomUUID();
        when(workflows.rerun(any(), any(), any())).thenAnswer(inv -> job());
        doThrow(new ProcessingException(org.springframework.http.HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "x")).when(ownership).garment(b);
        var first = boot(Duration.ofDays(1));
        var before = finished(first, first.start(key, List.of(a, b)).id());
        assertEquals(1, before.submitted());
        assertEquals(1, before.failed());

        var second = boot(Duration.ofDays(1));
        assertEquals(List.of(before), second.recent(), "list and progress are restored");
        assertEquals(before, second.get(before.id()).orElseThrow());
        clearInvocations(workflows);
        assertEquals(before.id(), second.start(key, List.of(b, a)).id(), "the same key returns the original batch");
        verifyNoInteractions(workflows);
        assertEquals(409, assertThrows(ProcessingException.class, () -> second.start(key, List.of(a))).status().value());

        signIn("noah");
        assertTrue(second.get(before.id()).isEmpty());
        assertTrue(second.recent().isEmpty());
    }

    @Test void anUnfinishedBatchResumesWhereItStoppedWithoutSubmittingTwice() throws Exception {
        var key = UUID.randomUUID(); var a = UUID.randomUUID(); var b = UUID.randomUUID(); var done = UUID.randomUUID().toString();
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO batch_recognize_run(id,owner_username,idem_key,total,garment_ids_json,checked_json,processed,submitted,job_ids_json,failures_json,finished,created_at_ms,updated_at_ms) VALUES(?,?,?,2,?,?,1,1,?,'[]',FALSE,?,?)",
            id, "mia", key.toString(), "[\"" + a + "\",\"" + b + "\"]", "[\"" + a + "\",\"" + b + "\"]", "[\"" + done + "\"]", System.currentTimeMillis(), System.currentTimeMillis());
        when(workflows.rerun(any(), any(), any())).thenAnswer(inv -> job());
        var batches = boot(Duration.ofDays(1));
        var view = finished(batches, id);
        assertEquals(2, view.submitted());
        assertEquals(done, view.jobIds().getFirst());
        verify(workflows, times(1)).rerun(eq(b), eq(BatchRecognize.requestKey("mia", key, b)), any());
        verify(workflows, never()).rerun(eq(a), any(), any());
        assertEquals(true, db.queryForObject("SELECT finished FROM batch_recognize_run WHERE id=?", Boolean.class, id));
        assertEquals(2, db.queryForObject("SELECT submitted FROM batch_recognize_run WHERE id=?", Integer.class, id));
    }

    @Test void aDisabledAccountsUnfinishedBatchIsClosedNotResumed() throws Exception {
        String id = UUID.randomUUID().toString(); var a = UUID.randomUUID();
        db.update("INSERT INTO batch_recognize_run(id,owner_username,idem_key,total,garment_ids_json,checked_json,processed,submitted,job_ids_json,failures_json,finished,created_at_ms,updated_at_ms) VALUES(?,?,?,1,?,?,0,0,'[]','[]',FALSE,?,?)",
            id, "gone", UUID.randomUUID().toString(), "[\"" + a + "\"]", "[\"" + a + "\"]", System.currentTimeMillis(), System.currentTimeMillis());
        var batches = boot(Duration.ofDays(1));
        signIn("gone");
        var view = finished(batches, id);
        assertEquals(1, view.failed());
        verifyNoInteractions(workflows);
    }

    @Test void finishedBatchesPastTheRetentionAreRemovedFromMemoryAndTable() throws Exception {
        when(workflows.rerun(any(), any(), any())).thenAnswer(inv -> job());
        var batches = boot(Duration.ofMillis(200));
        var view = finished(batches, batches.start(UUID.randomUUID(), List.of(UUID.randomUUID())).id());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM batch_recognize_run", Integer.class));
        batches.cleanup();
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM batch_recognize_run", Integer.class), "still inside the retention");
        TimeUnit.MILLISECONDS.sleep(300);
        batches.cleanup();
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM batch_recognize_run", Integer.class));
        assertTrue(batches.get(view.id()).isEmpty());
        assertTrue(boot(Duration.ofDays(1)).recent().isEmpty(), "nothing comes back after a restart either");
    }
}
