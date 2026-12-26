package com.local.ktv;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * 已点歌单上移、下移、置顶、随机打乱的单元测试。
 */
public final class QueueOrderHelperTest {

    private static Song song(String id, String title) {
        Song s = new Song();
        s.id = id;
        s.title = title;
        s.singer = "测试歌手";
        return s;
    }

    private static List<String> ids(List<Song> queue) {
        List<String> out = new ArrayList<>();
        for (Song s : queue) out.add(s.id);
        return out;
    }

    @Test
    public void moveUpDownAndTopPreservePlayingHead() {
        List<Song> queue = new ArrayList<>(Arrays.asList(
                song("1", "正在唱"),
                song("2", "待播A"),
                song("3", "待播B"),
                song("4", "待播C")
        ));
        String playingId = KtvStore.Companion.stableId(queue.get(0));

        // 正在唱不能动，第一首待播不能再上移
        assertFalse(QueueOrderHelper.moveUp(queue, playingId, playingId));
        assertFalse(QueueOrderHelper.moveUp(queue, KtvStore.Companion.stableId(queue.get(1)), playingId));

        // 待播B 上移 → 变成 [1, 3, 2, 4]
        assertTrue(QueueOrderHelper.moveUp(queue, KtvStore.Companion.stableId(queue.get(2)), playingId));
        assertEquals(Arrays.asList("1", "3", "2", "4"), ids(queue));

        // 待播B(现下标1) 下移 → 回到 [1, 2, 3, 4]
        assertTrue(QueueOrderHelper.moveDown(queue, KtvStore.Companion.stableId(queue.get(1)), playingId));
        assertEquals(Arrays.asList("1", "2", "3", "4"), ids(queue));

        // 最后一首不能继续下移
        assertFalse(QueueOrderHelper.moveDown(queue, KtvStore.Companion.stableId(queue.get(3)), playingId));

        // 待播C 置顶 → 排到正在唱之后 [1, 4, 2, 3]
        assertTrue(QueueOrderHelper.moveToTop(queue, KtvStore.Companion.stableId(queue.get(3)), playingId));
        assertEquals(Arrays.asList("1", "4", "2", "3"), ids(queue));
    }

    @Test
    public void shuffleWaitingOnlyShufflesUpcomingSongs() {
        List<Song> queue = new ArrayList<>(Arrays.asList(
                song("1", "正在唱"),
                song("2", "待播A"),
                song("3", "待播B"),
                song("4", "待播C"),
                song("5", "待播D")
        ));
        String playingId = KtvStore.Companion.stableId(queue.get(0));
        List<String> beforeWaiting = Arrays.asList("2", "3", "4", "5");

        boolean shuffled = QueueOrderHelper.shuffleWaiting(queue, playingId, new Random(42L));
        assertTrue(shuffled);
        // 正在播放的队首保持不变
        assertEquals("1", queue.get(0).id);
        // 待播集合元素完整且顺序已变化
        List<String> afterWaiting = ids(queue).subList(1, 5);
        assertEquals(4, afterWaiting.size());
        assertTrue(afterWaiting.containsAll(beforeWaiting));
        assertNotEquals(beforeWaiting, afterWaiting);
    }

    @Test
    public void shuffleReturnsFalseWhenFewerThanTwoWaitingSongs() {
        List<Song> queue = new ArrayList<>(Arrays.asList(
                song("1", "正在唱"),
                song("2", "唯一待播")
        ));
        String playingId = KtvStore.Companion.stableId(queue.get(0));
        assertFalse(QueueOrderHelper.shuffleWaiting(queue, playingId, new Random(1L)));
        assertEquals(Arrays.asList("1", "2"), ids(queue));
    }
}
