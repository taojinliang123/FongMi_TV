package com.fongmi.android.tv.player.exo;

import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;

import java.util.ArrayList;
import java.util.List;

/**
 * 轨道切换工具（应用本地实现，基于官方 TrackSelectionParameters）。
 * 轨道以 Format.id 标识（与 ExoCommand 的 aid/audio 命令语义一致），
 * 选择经官方 TrackSelectionParameters 的 Override 应用。
 */
final class TrackCycleUtil {

    private TrackCycleUtil() {
    }

    private record Entry(Tracks.Group group, int trackIndex, String id, boolean selected) {
    }

    private static List<Entry> collect(Player player, int trackType) {
        List<Entry> entries = new ArrayList<>();
        Tracks tracks = player.getCurrentTracks();
        int ordinal = 0;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != trackType) continue;
            for (int i = 0; i < group.length; i++) {
                String id = group.getTrackFormat(i).id;
                entries.add(new Entry(group, i, id != null ? id : String.valueOf(ordinal), group.isTrackSelected(i)));
                ordinal++;
            }
        }
        return entries;
    }

    private static boolean apply(Player player, Entry entry) {
        TrackSelectionOverride override = new TrackSelectionOverride(entry.group().getMediaTrackGroup(), entry.trackIndex());
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon().setTrackTypeDisabled(entry.group().getType(), false).setOverrideForType(override).build());
        return true;
    }

    static boolean cycleTrack(Player player, int trackType, boolean forward, boolean wraparound) {
        List<Entry> entries = collect(player, trackType);
        if (entries.isEmpty()) return false;
        int selected = -1;
        for (int i = 0; i < entries.size(); i++) if (entries.get(i).selected()) selected = i;
        int next = selected + (forward ? 1 : -1);
        if (next < 0 || next >= entries.size()) {
            if (!wraparound) return false;
            next = (next + entries.size()) % entries.size();
        }
        if (next == selected) return false;
        return apply(player, entries.get(next));
    }

    static boolean cycleTrack(Player player, int trackType, List<String> trackIds, boolean forward, boolean wraparound) {
        List<Entry> entries = collect(player, trackType);
        List<Entry> candidates = new ArrayList<>();
        for (Entry entry : entries) if (trackIds.contains(entry.id())) candidates.add(entry);
        if (candidates.isEmpty()) return false;
        int selected = -1;
        for (int i = 0; i < candidates.size(); i++) if (candidates.get(i).selected()) selected = i;
        int next = selected + (forward ? 1 : -1);
        if (next < 0 || next >= candidates.size()) {
            if (!wraparound && selected >= 0) return false;
            next = (next + candidates.size()) % candidates.size();
        }
        if (next == selected) return false;
        return apply(player, candidates.get(next));
    }

    static boolean selectTrack(Player player, int trackType, String trackId) {
        for (Entry entry : collect(player, trackType)) if (entry.id().equals(trackId)) return apply(player, entry);
        return false;
    }

    static boolean setTrackTypeDisabled(Player player, int trackType, boolean disabled) {
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon().setTrackTypeDisabled(trackType, disabled).build());
        return true;
    }

    static boolean resetTrackSelection(Player player, int trackType) {
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon().setTrackTypeDisabled(trackType, false).clearOverridesOfType(trackType).build());
        return true;
    }
}
