package com.fongmi.android.tv.player.track;

import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Player;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;

import com.fongmi.android.tv.bean.Track;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

public class TrackUtil {

    public static String describeFormat(Format format) {
        StringJoiner joiner = new StringJoiner(",");
        if (format.id != null) joiner.add(format.id);
        if (format.label != null) joiner.add(format.label);
        if (format.codecs != null) joiner.add(format.codecs);
        if (format.language != null) joiner.add(format.language);
        if (format.sampleMimeType != null) joiner.add(format.sampleMimeType);
        if (format.containerMimeType != null) joiner.add(format.containerMimeType);
        if (format.width != C.LENGTH_UNSET) joiner.add(String.valueOf(format.width));
        if (format.height != C.LENGTH_UNSET) joiner.add(String.valueOf(format.height));
        if (format.sampleRate != Format.NO_VALUE) joiner.add(String.valueOf(format.sampleRate));
        if (format.channelCount != C.LENGTH_UNSET) joiner.add(String.valueOf(format.channelCount));
        if (format.bitrate != Format.NO_VALUE) joiner.add(String.valueOf(format.bitrate));
        return joiner.toString();
    }

    public static String getSubtitleMimeType(String path) {
        if (TextUtils.isEmpty(path)) return "";
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".vtt")) return MimeTypes.TEXT_VTT;
        if (lower.endsWith(".ssa") || lower.endsWith(".ass")) return MimeTypes.TEXT_SSA;
        if (lower.endsWith(".ttml") || lower.endsWith(".xml") || lower.endsWith(".dfxp")) return MimeTypes.APPLICATION_TTML;
        return MimeTypes.APPLICATION_SUBRIP;
    }

    public static int count(Tracks tracks, int type) {
        return tracks.getGroups().stream().filter(trackGroup -> trackGroup.getType() == type).mapToInt(trackGroup -> trackGroup.length).sum();
    }

    public static Track createTrack(int type, String name, Format format, int ordinal) {
        Track track = new Track(type, name, describeFormat(format));
        track.setLabel(format.label);
        track.setLanguage(format.language);
        track.setMimeType(format.sampleMimeType);
        track.setOrdinal(ordinal);
        return track;
    }

    @Nullable
    public static Track fromSelection(Tracks tracks, TrackSelectionOverride selection, int role) {
        if (selection.trackIndices.size() != 1) return null;
        int selectionIndex = selection.trackIndices.get(0);
        int ordinal = 0;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != selection.getType()) continue;
            for (int i = 0; i < group.length; i++) {
                if (group.getMediaTrackGroup().equals(selection.mediaTrackGroup) && i == selectionIndex) return createSelectedTrack(group, i, ordinal, role);
                ordinal++;
            }
        }
        return null;
    }

    private static Track createSelectedTrack(Tracks.Group group, int index, int ordinal, int role) {
        Format format = group.getTrackFormat(index);
        String name = format.label == null ? "" : format.label;
        Track track = createTrack(group.getType(), name, format, ordinal);
        track.setRole(role);
        track.setSelected(true);
        return track;
    }

    /**
     * 捕获当前手动选轨（Override，含空 Override 禁用组）供引擎切换/换提取器后恢复：
     * 新引擎/新媒体源的 TrackGroup 身份已变，旧 Override 直接失效，须按格式描述重新匹配。
     * includeSelected=true（IJK 等无 Override 概念的引擎）时改捕获当前已选音/字幕轨。
     */
    public static List<Track> captureSelections(Player player, boolean includeSelected) {
        List<Track> result = new ArrayList<>();
        Tracks tracks = player.getCurrentTracks();
        if (tracks.isEmpty()) return result;
        if (includeSelected) {
            for (Tracks.Group group : tracks.getGroups()) {
                if (group.getType() != C.TRACK_TYPE_AUDIO && group.getType() != C.TRACK_TYPE_TEXT) continue;
                int ordinal = 0;
                for (Tracks.Group other : tracks.getGroups()) {
                    if (other.getType() != group.getType()) continue;
                    for (int i = 0; i < other.length; i++) {
                        if (other == group && group.isTrackSelected(i)) result.add(createSelectedTrack(group, i, ordinal, Track.ROLE_PRIMARY));
                        ordinal++;
                    }
                }
            }
            return result;
        }
        for (TrackSelectionOverride override : player.getTrackSelectionParameters().overrides.values()) {
            if (override.trackIndices.isEmpty()) {
                // 空 Override 是禁用该组：以组内首轨格式为锚，恢复时重建空 Override
                int ordinal = 0;
                for (Tracks.Group group : tracks.getGroups()) {
                    if (group.getType() != override.getType()) continue;
                    for (int i = 0; i < group.length; i++) {
                        if (group.getMediaTrackGroup().equals(override.mediaTrackGroup) && i == 0) {
                            Track track = createTrack(group.getType(), "", group.getTrackFormat(i), ordinal);
                            track.setSelected(false);
                            result.add(track);
                        }
                        ordinal++;
                    }
                }
            } else {
                Track track = fromSelection(tracks, override, Track.ROLE_PRIMARY);
                if (track != null) result.add(track);
            }
        }
        // 整类型禁用（如关视频轨）可能没有对应空 Override：以该类型首轨为锚补一条未选轨，
        // 否则切引擎/换提取器恢复时禁用丢失、画面自己回来
        for (int type : player.getTrackSelectionParameters().disabledTrackTypes) {
            if (result.stream().anyMatch(track -> track.getType() == type && !track.isSelected())) continue;
            int ordinal = 0;
            for (Tracks.Group group : tracks.getGroups()) {
                if (group.getType() != type) continue;
                if (group.length > 0) {
                    Track track = createTrack(type, "", group.getTrackFormat(0), ordinal);
                    track.setSelected(false);
                    result.add(track);
                    break;
                }
                ordinal += group.length;
            }
        }
        return result;
    }

    public static void reset(Player player) {
        player.setTrackSelectionParameters(createResetBuilder(player).build());
    }

    private static TrackSelectionParameters.Builder createResetBuilder(Player player) {
        return player.getTrackSelectionParameters().buildUpon().clearOverrides().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false).setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false);
    }

    @Nullable
    public static TrackSelectionOverride findSelection(Player player, Track track) {
        TrackInfo info = find(player.getCurrentTracks(), track);
        return info == null ? null : new TrackSelectionOverride(info.trackGroup.getMediaTrackGroup(), info.trackIndex);
    }

    @Nullable
    private static TrackInfo find(Tracks tracks, Track track) {
        TrackInfo exactMatch = null;
        TrackInfo ordinalMatch = null;
        TrackInfo semanticMatch = null;
        int bestScore = 0;
        int bestDistance = Integer.MAX_VALUE;
        int ordinal = 0;
        for (Tracks.Group trackGroup : tracks.getGroups()) {
            if (trackGroup.getType() != track.getType()) continue;
            for (int i = 0; i < trackGroup.length; i++) {
                Format format = trackGroup.getTrackFormat(i);
                TrackInfo candidate = new TrackInfo(trackGroup, i);
                if (track.getFormat() != null && track.getFormat().equals(describeFormat(format))) {
                    if (ordinal == track.getOrdinal()) return candidate;
                    if (exactMatch == null) exactMatch = candidate;
                }
                if (ordinal == track.getOrdinal()) ordinalMatch = candidate;
                if (track.getType() == C.TRACK_TYPE_TEXT) {
                    int score = getMatchScore(track, format);
                    int distance = Math.abs(ordinal - track.getOrdinal());
                    if (score > bestScore || (score == bestScore && score > 0 && distance < bestDistance)) {
                        semanticMatch = candidate;
                        bestScore = score;
                        bestDistance = distance;
                    }
                }
                ordinal++;
            }
        }
        if (exactMatch != null) return exactMatch;
        if (semanticMatch != null) return semanticMatch;
        if (normalize(track.getLabel()) != null || normalizeLanguage(track.getLanguage()) != null) return null;
        return ordinalMatch;
    }

    private static int getMatchScore(Track track, Format format) {
        String label = normalize(track.getLabel());
        String language = normalizeLanguage(track.getLanguage());
        String mimeType = normalize(track.getMimeType());
        String candidateLanguage = normalizeLanguage(format.language);
        boolean labelMatches = label != null && label.equals(normalize(format.label));
        boolean languageMatches = language != null && language.equals(candidateLanguage);
        if (language != null && candidateLanguage != null && !languageMatches) return 0;
        boolean mimeTypeMatches = mimeType != null && mimeType.equals(normalize(format.sampleMimeType));
        if (languageMatches) return 4 + (labelMatches ? 2 : 0) + (mimeTypeMatches ? 1 : 0);
        if (labelMatches) return 2 + (mimeTypeMatches ? 1 : 0);
        if (label == null && language == null && mimeTypeMatches) return 1;
        return 0;
    }

    @Nullable
    private static String normalize(@Nullable CharSequence value) {
        if (value == null) return null;
        String normalized = value.toString().trim();
        return normalized.isEmpty() ? null : normalized.toLowerCase(Locale.ROOT);
    }

    @Nullable
    private static String normalizeLanguage(@Nullable String language) {
        String normalized = normalize(language);
        return C.LANGUAGE_UNDETERMINED.equals(normalized) ? null : normalized;
    }

    public static boolean setTrackSelection(Player player, Track track) {
        TrackSelectionOverride override = findRestorationOverride(player.getCurrentTracks(), track);
        if (override == null) return false;
        TrackSelectionParameters.Builder builder = player.getTrackSelectionParameters().buildUpon().setOverrideForType(override);
        // 关视频/音频轨须整类型禁用：空 Override 只禁一组，DASH 多 adaptation set 的第二组会被自动选中。
        // 字幕不整类型禁用（会连副轨一起关）；重新选轨时解除禁用，空 Override 保留作恢复锚点。
        if (track.getType() == C.TRACK_TYPE_VIDEO || track.getType() == C.TRACK_TYPE_AUDIO) builder.setTrackTypeDisabled(track.getType(), !track.isSelected());
        player.setTrackSelectionParameters(builder.build());
        return true;
    }

    @Nullable
    public static TrackSelectionOverride findRestorationOverride(Tracks tracks, Track track) {
        if (track.isSecondary()) return null;
        TrackInfo info = find(tracks, track);
        if (info != null) return createOverride(track, info);
        if (track.isSelected()) return null;
        for (Tracks.Group group : tracks.getGroups()) if (group.getType() == track.getType()) return new TrackSelectionOverride(group.getMediaTrackGroup(), List.of());
        return null;
    }

    public static List<Track> setTrackSelection(Player player, List<Track> tracks) {
        TrackSelectionParameters.Builder builder = createResetBuilder(player);
        Map<Integer, TrackSelectionOverride> overridesByType = new HashMap<>();
        List<Track> pending = new ArrayList<>();
        Tracks currentTracks = player.getCurrentTracks();
        for (Track track : tracks) putOverride(currentTracks, track, overridesByType, pending);
        overridesByType.values().forEach(builder::setOverrideForType);
        // 跨集恢复关视频/音频轨同样整类型禁用（多组只禁一组不够）；同类型有已选轨时不禁用，字幕不整类型禁用。
        // 轨道未到齐的关轨进 pending，retryPendingTrackSelection 走单条版补禁用。
        for (int type : new int[]{C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO}) {
            boolean selected = tracks.stream().anyMatch(track -> track.getType() == type && track.isSelected() && !track.isSecondary());
            boolean disabled = tracks.stream().anyMatch(track -> track.getType() == type && !track.isSelected() && !track.isSecondary()
                    && overridesByType.containsKey(type));
            if (disabled && !selected) builder.setTrackTypeDisabled(type, true);
        }
        player.setTrackSelectionParameters(builder.build());
        return pending;
    }

    private static void putOverride(Tracks currentTracks, Track track, Map<Integer, TrackSelectionOverride> overridesByType, List<Track> pending) {
        if (track.isSecondary()) return;
        TrackSelectionOverride override = findRestorationOverride(currentTracks, track);
        if (override == null) {
            pending.add(track);
            return;
        }
        if (track.isSelected()) overridesByType.put(override.getType(), override);
        else overridesByType.putIfAbsent(override.getType(), override);
    }

    private static TrackSelectionOverride createOverride(Track track, TrackInfo info) {
        TrackGroup group = info.trackGroup.getMediaTrackGroup();
        return track.isSelected() ? new TrackSelectionOverride(group, info.trackIndex) : new TrackSelectionOverride(group, List.of());
    }

    private record TrackInfo(Tracks.Group trackGroup, int trackIndex) {
    }
}
