package com.smartcloset.storage;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** The deletion queue keeps an entry until the store confirms the files are gone, however often the store fails. */
class BlobDeletionsTest {
    static final long MINUTE = 60_000L, DAY = 86_400_000L;
    @TempDir Path storage;
    JdbcTemplate jdbc;
    boolean down;
    LocalBlobStore files;
    BlobDeletions queue;

    @BeforeEach void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1"));
        jdbc.execute("CREATE TABLE blob_deletion(id VARCHAR(36) PRIMARY KEY,kind VARCHAR(16),target VARCHAR(512),reason VARCHAR(16),passes_left INTEGER,attempts INTEGER,not_before_ms BIGINT,last_error VARCHAR(200),created_at_ms BIGINT)");
        files = new LocalBlobStore(storage) {
            @Override public void delete(String key) throws IOException { if (down) throw new IOException("bucket down"); super.delete(key); }
        };
        var properties = org.mockito.Mockito.mock(com.smartcloset.ClosetProperties.class);
        org.mockito.Mockito.when(properties.storageDir()).thenReturn(storage);
        queue = new BlobDeletions(jdbc, files, new ImageVariants(files, storage.resolve("cache")), new DefaultListableBeanFactory().getBeanProvider(BlobDeletions.Handler.class), properties, false);
    }

    @Test void anOutageIsRetriedLaterAndNothingIsForgotten() throws Exception {
        files.put("workflows/a/input.png", new byte[] {1}, "image/png");
        files.put("workflows/ab/input.png", new byte[] {1}, "image/png");
        queue.enqueue(BlobDeletions.PREFIX, "workflows/a/", "TRASH", 1);
        long now = System.currentTimeMillis() + 1;
        down = true;
        assertEquals(0, queue.drain(now));
        assertEquals(1, queue.status().pending());
        assertEquals(0, queue.drain(now + MINUTE / 2), "waits before trying again");
        for (int i = 0; i < 6; i++) { now += 7 * 60 * MINUTE; queue.drain(now); }
        assertEquals(1, queue.status().failing());
        assertTrue(files.exists("workflows/a/input.png"));
        down = false;
        assertEquals(1, queue.drain(now + 7 * 60 * MINUTE));
        assertEquals(0, queue.status().pending());
        assertFalse(Files.exists(storage.resolve("workflows/a")), "the empty directory goes too");
        assertTrue(files.exists("workflows/ab/input.png"), "a similar name is left alone");
    }

    @Test void aSecondPassRemovesFilesWrittenLate() throws Exception {
        files.put("workflows/a/input.png", new byte[] {1}, "image/png");
        queue.enqueue(BlobDeletions.PREFIX, "workflows/a/", "ACCOUNT", 2);
        long now = System.currentTimeMillis() + 1;
        assertEquals(0, queue.drain(now));
        assertFalse(files.exists("workflows/a/input.png"));
        files.put("workflows/a/late.png", new byte[] {1}, "image/png");
        assertEquals(1, queue.drain(now + DAY));
        assertFalse(files.exists("workflows/a/late.png"));
        assertEquals(0, queue.status().pending());
    }

    @Test void targetsOutsideTheStorageAreRefused() {
        for (String bad : new String[] {"", "/", "../x/", "workflows/a", "workflows/../../x/"})
            assertThrows(IllegalArgumentException.class, () -> queue.enqueue(BlobDeletions.PREFIX, bad, "TRASH", 1), bad);
    }
}
