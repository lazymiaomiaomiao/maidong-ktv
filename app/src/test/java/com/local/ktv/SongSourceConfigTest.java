package com.local.ktv;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class SongSourceConfigTest {

    @Test
    public void defaultHostsContainsPrimaryAndBackups() {
        assertTrue(SongSourceConfig.DEFAULT_HOSTS.size() >= 6);
        assertEquals("http://e.ac19.cn", SongSourceConfig.DEFAULT_HOSTS.get(0));
        assertTrue(SongSourceConfig.DEFAULT_HOSTS.contains("http://w345.my"));
        assertTrue(SongSourceConfig.DEFAULT_HOSTS.contains("http://desktok.top"));
        assertTrue(SongSourceConfig.DEFAULT_HOSTS.contains("http://zk.ktv1.top:6677"));
    }

    @Test
    public void parseHostsIgnoresCommentsBlanksAndInvalidLines() {
        String raw = "# custom sources\n"
                + "\n"
                + "http://custom1.example.com:8080/  # inline comment\n"
                + "https://custom2.example.com\n"
                + "ftp://ignored.example.com\n"
                + "not-a-url\n"
                + "http://custom1.example.com:8080\n";
        List<String> parsed = SongSourceConfig.parseHosts(raw);
        assertEquals(
                Arrays.asList("http://custom1.example.com:8080", "https://custom2.example.com"),
                parsed
        );
    }

    @Test
    public void mergeHostsPrependsPreferredAndDeduplicates() {
        List<String> merged = SongSourceConfig.mergeHosts(
                Arrays.asList("http://custom.example.com/", "http://zk.ktv1.top:6677"),
                Arrays.asList("http://e.ac19.cn", "http://zk.ktv1.top:6677", "http://w345.my")
        );
        assertEquals(
                Arrays.asList(
                        "http://custom.example.com",
                        "http://zk.ktv1.top:6677",
                        "http://e.ac19.cn",
                        "http://w345.my"
                ),
                merged
        );
    }
}
