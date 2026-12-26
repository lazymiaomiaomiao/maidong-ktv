package com.local.ktv;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 本地歌曲缓存 LRU 淘汰算法单元测试。
 */
public final class SongCacheLruManagerTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private File writeSizedFile(File dir, String name, int bytes) throws IOException {
        File file = new File(dir, name);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(new byte[bytes]);
        }
        return file;
    }

    @Test
    public void evictsLeastRecentlyUsedUntilWithinCap() throws IOException {
        File cacheDir = tempFolder.newFolder("songs");
        File indexFile = new File(tempFolder.getRoot(), "lru.tsv");
        SongCacheLruManager manager = new SongCacheLruManager(indexFile);

        File a = writeSizedFile(cacheDir, "a.ts", 400);
        File b = writeSizedFile(cacheDir, "b.ts", 400);
        File c = writeSizedFile(cacheDir, "c.ts", 400);

        manager.touch(a, 1000L);
        manager.touch(b, 2000L);
        manager.touch(c, 3000L);

        SongCacheLruManager.EvictionReport report =
                manager.evictIfNeeded(cacheDir, 800L, Collections.<String>emptySet(), f -> kotlin.Unit.INSTANCE, f -> kotlin.Unit.INSTANCE);

        assertEquals(1, report.getDeletedFiles().size());
        assertEquals("a.ts", report.getDeletedFiles().get(0).getName());
        assertEquals(400L, report.getFreedBytes());
        assertEquals(800L, report.getRemainingBytes());
        assertFalse(a.exists());
        assertTrue(b.exists());
        assertTrue(c.exists());
    }

    @Test
    public void touchPromotesOlderFileAndEvictsColdFile() throws IOException {
        File cacheDir = tempFolder.newFolder("songs2");
        File indexFile = new File(tempFolder.getRoot(), "lru2.tsv");
        SongCacheLruManager manager = new SongCacheLruManager(indexFile);

        File a = writeSizedFile(cacheDir, "a.ts", 400);
        File b = writeSizedFile(cacheDir, "b.ts", 400);
        File c = writeSizedFile(cacheDir, "c.ts", 400);

        manager.touch(a, 1000L);
        manager.touch(b, 2000L);
        manager.touch(c, 3000L);
        // 重新唱了 a.ts，使其成为最近使用；此时最久未使用的是 b.ts。
        manager.touch(a, 4000L);

        SongCacheLruManager.EvictionReport report =
                manager.evictIfNeeded(cacheDir, 800L, Collections.<String>emptySet(), f -> kotlin.Unit.INSTANCE, f -> kotlin.Unit.INSTANCE);

        assertEquals(1, report.getDeletedFiles().size());
        assertEquals("b.ts", report.getDeletedFiles().get(0).getName());
        assertTrue(a.exists());
        assertFalse(b.exists());
        assertTrue(c.exists());
    }

    @Test
    public void neverEvictsProtectedPlayingOrQueuedFiles() throws IOException {
        File cacheDir = tempFolder.newFolder("songs3");
        File indexFile = new File(tempFolder.getRoot(), "lru3.tsv");
        SongCacheLruManager manager = new SongCacheLruManager(indexFile);

        File a = writeSizedFile(cacheDir, "a.ts", 400);
        File b = writeSizedFile(cacheDir, "b.ts", 400);
        File c = writeSizedFile(cacheDir, "c.ts", 400);

        manager.touch(a, 1000L);
        manager.touch(b, 2000L);
        manager.touch(c, 3000L);

        Set<String> protectedNames = new HashSet<>();
        protectedNames.add("a.ts");

        SongCacheLruManager.EvictionReport report =
                manager.evictIfNeeded(cacheDir, 800L, protectedNames, f -> kotlin.Unit.INSTANCE, f -> kotlin.Unit.INSTANCE);

        assertEquals(1, report.getDeletedFiles().size());
        assertEquals("b.ts", report.getDeletedFiles().get(0).getName());
        assertTrue(a.exists());
        assertFalse(b.exists());
        assertTrue(c.exists());
    }

    @Test
    public void persistsLruOrderAcrossRestart() throws IOException {
        File cacheDir = tempFolder.newFolder("songs4");
        File indexFile = new File(tempFolder.getRoot(), "lru4.tsv");

        File a = writeSizedFile(cacheDir, "a.ts", 500);
        File b = writeSizedFile(cacheDir, "b.ts", 500);
        File c = writeSizedFile(cacheDir, "c.ts", 500);

        SongCacheLruManager firstRun = new SongCacheLruManager(indexFile);
        firstRun.touch(a, 1000L);
        firstRun.touch(b, 2000L);
        firstRun.touch(c, 3000L);
        firstRun.touch(a, 5000L);

        // 模拟应用重启后重新实例化管理器
        SongCacheLruManager secondRun = new SongCacheLruManager(indexFile);
        SongCacheLruManager.EvictionReport report =
                secondRun.evictIfNeeded(cacheDir, 1000L, Collections.<String>emptySet(), f -> kotlin.Unit.INSTANCE, f -> kotlin.Unit.INSTANCE);

        assertEquals(1, report.getDeletedFiles().size());
        assertEquals("b.ts", report.getDeletedFiles().get(0).getName());
        assertTrue(a.exists());
        assertFalse(b.exists());
        assertTrue(c.exists());
    }
}
