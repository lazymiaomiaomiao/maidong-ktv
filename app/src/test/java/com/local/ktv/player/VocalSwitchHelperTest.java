package com.local.ktv.player;

import com.local.ktv.Song;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public final class VocalSwitchHelperTest {

    @Test
    public void dualTrackAccomp2MapsFirstTrackToOriginalAndSecondToAccompany() {
        List<Integer> tracks = Arrays.asList(1, 2);
        assertEquals(Integer.valueOf(1), VocalSwitchHelper.targetAudioTrackIndex(tracks, true, 2));
        assertEquals(Integer.valueOf(2), VocalSwitchHelper.targetAudioTrackIndex(tracks, false, 2));
    }

    @Test
    public void dualTrackAccomp1MapsFirstTrackToAccompanyAndSecondToOriginal() {
        List<Integer> tracks = Arrays.asList(1, 2);
        assertEquals(Integer.valueOf(2), VocalSwitchHelper.targetAudioTrackIndex(tracks, true, 1));
        assertEquals(Integer.valueOf(1), VocalSwitchHelper.targetAudioTrackIndex(tracks, false, 1));
    }

    @Test
    public void dualTrackUnknownAccompDefaultsToMajorityConvention() {
        List<Integer> tracks = Arrays.asList(1, 2);
        assertEquals(Integer.valueOf(1), VocalSwitchHelper.targetAudioTrackIndex(tracks, true, 0));
        assertEquals(Integer.valueOf(2), VocalSwitchHelper.targetAudioTrackIndex(tracks, false, 0));
    }

    @Test
    public void singleTrackReturnsNull() {
        assertNull(VocalSwitchHelper.targetAudioTrackIndex(Collections.singletonList(1), true, 2));
        assertNull(VocalSwitchHelper.targetAudioTrackIndex(Collections.<Integer>emptyList(), false, 1));
    }

    @Test
    public void channelVolumesMatchAccompModes() {
        Song accomp1 = new Song();
        accomp1.accomp = 1;
        assertArrayEquals(new float[]{0f, 1f}, VocalSwitchHelper.channelVolumes(accomp1, true), 0.001f);
        assertArrayEquals(new float[]{1f, 0f}, VocalSwitchHelper.channelVolumes(accomp1, false), 0.001f);

        Song accomp2 = new Song();
        accomp2.accomp = 2;
        assertArrayEquals(new float[]{1f, 0f}, VocalSwitchHelper.channelVolumes(accomp2, true), 0.001f);
        assertArrayEquals(new float[]{0f, 1f}, VocalSwitchHelper.channelVolumes(accomp2, false), 0.001f);
    }
}
