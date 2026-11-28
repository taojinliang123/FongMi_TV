package com.fongmi.android.tv.player.subtitle;

import androidx.annotation.Nullable;
import androidx.media3.common.TrackSelectionOverride;

import java.util.List;
import java.util.Objects;

/**
 * 字幕轨选择状态快照（应用本地值类型）。
 * 官方 Media3 只支持单条字幕轨：primarySelection 由当前 Tracks 推导，
 * 双字幕相关字段恒为空（activeSecondarySelection / requestedSecondarySelection 为 null、
 * secondaryCandidates 为空、secondaryPromotedToPrimary 为 false）。
 */
public final class SubtitleSelectionSnapshot {

    public static final SubtitleSelectionSnapshot EMPTY = new SubtitleSelectionSnapshot(null, null, null, List.of(), false);

    @Nullable
    public final TrackSelectionOverride primarySelection;
    @Nullable
    public final TrackSelectionOverride activeSecondarySelection;
    @Nullable
    public final TrackSelectionOverride requestedSecondarySelection;
    public final List<TrackSelectionOverride> secondaryCandidates;
    public final boolean secondaryPromotedToPrimary;

    public SubtitleSelectionSnapshot(@Nullable TrackSelectionOverride primarySelection,
                                     @Nullable TrackSelectionOverride activeSecondarySelection,
                                     @Nullable TrackSelectionOverride requestedSecondarySelection,
                                     List<TrackSelectionOverride> secondaryCandidates,
                                     boolean secondaryPromotedToPrimary) {
        this.primarySelection = primarySelection;
        this.activeSecondarySelection = activeSecondarySelection;
        this.requestedSecondarySelection = requestedSecondarySelection;
        this.secondaryCandidates = secondaryCandidates == null ? List.of() : List.copyOf(secondaryCandidates);
        this.secondaryPromotedToPrimary = secondaryPromotedToPrimary;
    }

    public boolean isPrimary(@Nullable TrackSelectionOverride selection) {
        return selection != null && selection.equals(primarySelection);
    }

    public boolean isActiveSecondary(@Nullable TrackSelectionOverride selection) {
        return selection != null && selection.equals(activeSecondarySelection);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof SubtitleSelectionSnapshot other)) return false;
        return secondaryPromotedToPrimary == other.secondaryPromotedToPrimary
                && Objects.equals(primarySelection, other.primarySelection)
                && Objects.equals(activeSecondarySelection, other.activeSecondarySelection)
                && Objects.equals(requestedSecondarySelection, other.requestedSecondarySelection)
                && secondaryCandidates.equals(other.secondaryCandidates);
    }

    @Override
    public int hashCode() {
        return Objects.hash(primarySelection, activeSecondarySelection, requestedSecondarySelection, secondaryCandidates, secondaryPromotedToPrimary);
    }
}
