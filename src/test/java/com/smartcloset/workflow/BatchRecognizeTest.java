package com.smartcloset.workflow;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.security.ClosetOwnership;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BatchRecognizeTest {
    WorkflowService workflows = mock(WorkflowService.class);
    ClosetOwnership ownership = mock(ClosetOwnership.class);
    JdbcTemplate db = mock(JdbcTemplate.class);
    BatchRecognize batches = new BatchRecognize(workflows, ownership, db);

    @BeforeEach void signIn() { SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("mia", "x", List.of())); }
    @AfterEach void signOut() { SecurityContextHolder.clearContext(); }

    private Workflow.Job job(UUID id) { var job = mock(Workflow.Job.class); when(job.id()).thenReturn(id); return job; }
    private BatchRecognize.View finished(String id) throws Exception {
        for (int i = 0; i < 100; i++) { var view = batches.get(id).orElseThrow(); if (view.finished()) return view; TimeUnit.MILLISECONDS.sleep(50); }
        fail("batch did not finish"); return null;
    }

    @Test void submitsEveryGarmentOnTheServerAndCountsProgress() throws Exception {
        var a = UUID.randomUUID(); var b = UUID.randomUUID();
        var j1 = job(UUID.randomUUID()); var j2 = job(UUID.randomUUID());
        when(workflows.rerun(any(), any(), any())).thenReturn(j1, j2);
        when(db.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(List.of("SUCCEEDED", "RUNNING"));
        var started = batches.start(UUID.randomUUID(), List.of(a, b, a));
        assertEquals(2, started.total(), "duplicates are counted once");
        var done = finished(started.id());
        assertEquals(2, done.submitted());
        assertEquals(2, done.jobIds().size());
        assertEquals(1, done.completed());
        assertEquals(1, done.succeeded());
        verify(workflows, times(2)).rerun(any(), any(), argThat(request -> request.steps().size() == 1 && request.steps().get(0).type() == Workflow.Type.RECOGNIZE));
    }

    @Test void garmentsOfOthersAndFailedSubmissionsAreReportedNotFatal() throws Exception {
        var mine = UUID.randomUUID(); var foreign = UUID.randomUUID(); var broken = UUID.randomUUID();
        doThrow(new ProcessingException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "没有找到该内容。")).when(ownership).garment(foreign);
        var j = job(UUID.randomUUID());
        when(workflows.rerun(eq(mine), any(), any())).thenReturn(j);
        when(workflows.rerun(eq(broken), any(), any())).thenThrow(new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID", "图片文件已损坏"));
        when(db.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(List.of());
        var done = finished(batches.start(UUID.randomUUID(), List.of(mine, foreign, broken)).id());
        assertEquals(3, done.total());
        assertEquals(1, done.submitted());
        assertEquals(2, done.failed());
        assertTrue(done.failures().stream().anyMatch(f -> f.garmentId().equals(broken.toString()) && f.message().contains("损坏")));
    }

    @Test void theSameKeyDoesNotStartTheBatchTwice() throws Exception {
        var key = UUID.randomUUID(); var a = UUID.randomUUID(); var j = job(UUID.randomUUID());
        when(workflows.rerun(any(), any(), any())).thenReturn(j);
        when(db.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(List.of());
        var first = batches.start(key, List.of(a));
        assertEquals(first.id(), batches.start(key, List.of(a)).id());
        finished(first.id());
        verify(workflows, times(1)).rerun(any(), any(), any());
    }

    @Test void limitsAndOwnership() {
        assertThrows(ProcessingException.class, () -> batches.start(UUID.randomUUID(), List.of()));
        assertThrows(ProcessingException.class, () -> batches.start(UUID.randomUUID(), Collections.nCopies(BatchRecognize.MAX + 1, 0).stream().map(x -> UUID.randomUUID()).toList()));
        var started = batches.start(UUID.randomUUID(), List.of(UUID.randomUUID()));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("someone-else", "x", List.of()));
        assertTrue(batches.get(started.id()).isEmpty(), "another user cannot read the progress");
        assertTrue(batches.recent().isEmpty());
    }
}
