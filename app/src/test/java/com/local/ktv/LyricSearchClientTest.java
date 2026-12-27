package com.local.ktv;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 歌词反查、SmartBox 书名提取、噪声过滤与「匹配度 + 热度降序」加权排序单元测试。
 */
public final class LyricSearchClientTest {

    @Test
    public void normalizeTitleAndExtractBookTitleWorkCleanly() {
        assertEquals("晴天", LyricSearchClient.normalizeTitle("晴天 (Live)"));
        assertEquals("可惜没如果", LyricSearchClient.normalizeTitle("可惜没如果(HD)"));
        assertEquals("犯错", LyricSearchClient.extractBookTitle("《犯错》"));
        assertEquals("客官不可以", LyricSearchClient.extractBookTitle("《客官不可以》"));
        assertEquals("", LyricSearchClient.extractBookTitle("三亚"));
        assertTrue(LyricSearchClient.isNoiseHint("我每天都有生命危险【生姜茶】无CP修仙爽文"));
        assertFalse(LyricSearchClient.isNoiseHint("我每天都这么的难过"));
    }

    @Test
    public void extractSnippetPicksHighlightedLyricLineAndSkipsCredits() {
        String qqContent = "晴天 - 周杰伦 (Jay Chou)\\n词：周杰伦\\n曲：周杰伦\\n"
                + "<em>故事的小黄花</em>\\n从出生那年就飘着\\n童年的荡秋千";
        String snippet = LyricSearchClient.extractSnippet(qqContent, "故事的小黄花");
        assertEquals("故事的小黄花，从出生那年就飘着", snippet);
    }

    @Test
    public void weightedLocalMatchPrefersHotOriginalAndSmartBoxLyricOverDjOrObscure() {
        LyricSearchClient.Candidate smartBoxHit = new LyricSearchClient.Candidate(
                "犯错", "犯错", "", "我每天都这么的难过", 45.95, true, 0, true, false);
        LyricSearchClient.Candidate djHit = new LyricSearchClient.Candidate(
                "我每天都这么的难过 (犯错DJ)", "我每天都这么的难过", "DJ王保保", "", 2.0, false, 2, false, false);

        int fanCuoScore = LyricSearchClient.scoreLocalMatch(smartBoxHit, "犯错(HD)", "斯琴高丽、顾峰", 120000, "我每天都");
        int djScore = LyricSearchClient.scoreLocalMatch(djHit, "我每天都这么的难过(DJ版)", "DJ王保保", 500, "我每天都");

        assertTrue(fanCuoScore > djScore);
    }

    @Test
    public void weightedSongQueryBalancesExactMatchAndHotnessDescending() {
        int exactHot = LyricSearchClient.scoreSongQueryMatch("犯错", "犯错(HD)", "斯琴高丽", 150000, "FC");
        int exactCold = LyricSearchClient.scoreSongQueryMatch("犯错", "犯错", "未知翻唱", 100, "FC");
        int djEdition = LyricSearchClient.scoreSongQueryMatch("犯错", "犯错(DJ版)", "DJ某人", 150000, "FC");
        int partialHot = LyricSearchClient.scoreSongQueryMatch("犯错", "我不想犯错", "某歌手", 200000, "WBXFC");

        // 同匹配度按热度降序，且原版优于 DJ 版，精确匹配优于仅包含
        assertTrue(exactHot > exactCold);
        assertTrue(exactHot > djEdition);
        assertTrue(exactHot > partialHot);
    }

    @Test
    public void unifiedRankingPrefersHotLyricHitOverColdSameTitleSong() {
        // 真实案例：搜「我做错了什么」，27 万热度的《犯错》（精准命中歌词）应排在冷门同名歌（1000 热度）之前；
        // 但如果本身就是大热同名金曲（20 万热度的《可惜没如果》），仍应高分稳居前列。
        LyricSearchClient.Candidate fanCuoCand = new LyricSearchClient.Candidate(
                "犯错", "犯错", "顾峰、斯琴高丽", "到底我做错了什么，既然你并没有犯错", 25.0, false, 0, true, false);
        int hotLyricHit = LyricSearchClient.scoreLyricHitForUnified(
                fanCuoCand, "犯错(HD)", "顾峰、斯琴高丽", 275180, "我做错了什么");
        int coldExactTitle = LyricSearchClient.scoreSongQueryMatch(
                "我做错了什么", "我做错了什么(HD)", "水儿", 1000, "WZCLLM");
        int hotExactTitle = LyricSearchClient.scoreSongQueryMatch(
                "可惜没如果", "可惜没如果(HD)", "林俊杰", 220000, "KXMRG");

        assertTrue(hotLyricHit > coldExactTitle);
        assertTrue(hotExactTitle > coldExactTitle);
    }

    @Test
    public void extractSnippetSkipsCopyrightDisclaimerAndSingleStopwordNoise() {
        String qqCopyrightNoise = "旧歌重听旧事重提 - 佳艺\\n词：某人\\n曲：某人\\n"
                + "「未经著作权人许可，不<em>得</em>翻唱翻录或使用」\\n"
                + "今天天气真不错";
        String snippet = LyricSearchClient.extractSnippet(qqCopyrightNoise, "沉默的难过");
        assertEquals("", snippet);
        assertFalse(LyricSearchClient.isExactPhraseMatch(qqCopyrightNoise, "旧歌重听旧事重提", "沉默的难过"));
    }
}
