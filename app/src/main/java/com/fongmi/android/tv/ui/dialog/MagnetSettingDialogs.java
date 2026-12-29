package com.fongmi.android.tv.ui.dialog;

import android.content.Context;
import android.text.InputType;
import android.widget.EditText;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.setting.MagnetSetting;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/** 磁力种子引擎设置对话框（手机/电视共用）：引擎三选一、Tracker 订阅多行编辑、代理前缀编辑。 */
public final class MagnetSettingDialogs {

    private MagnetSettingDialogs() {
    }

    public static String[] engineLabels(Context context) {
        return new String[]{context.getString(R.string.player_magnet_thunder), context.getString(R.string.player_magnet_torrent), context.getString(R.string.player_magnet_both)};
    }

    public static void showEngine(Context context, Runnable onChanged) {
        new MaterialAlertDialogBuilder(context).setTitle(R.string.player_magnet_engine).setNegativeButton(R.string.dialog_negative, null)
                .setSingleChoiceItems(engineLabels(context), MagnetSetting.getEngine(), (dialog, which) -> {
                    MagnetSetting.putEngine(which);
                    dialog.dismiss();
                    onChanged.run();
                }).show();
    }

    public static void showTrackerSubs(Context context) {
        EditText input = new EditText(context);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(4);
        input.setHint(R.string.player_magnet_tracker_subs_hint);
        input.setText(MagnetSetting.getTrackerSubs());
        new MaterialAlertDialogBuilder(context).setTitle(R.string.player_magnet_tracker_subs).setView(input)
                .setNegativeButton(R.string.dialog_negative, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> MagnetSetting.putTrackerSubs(input.getText().toString()))
                .show();
    }

    public static void showProxy(Context context) {
        EditText input = new EditText(context);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(3);
        input.setHint(R.string.player_magnet_proxy_hint);
        input.setText(MagnetSetting.getProxy());
        new MaterialAlertDialogBuilder(context).setTitle(R.string.player_magnet_proxy).setView(input)
                .setNegativeButton(R.string.dialog_negative, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> MagnetSetting.putProxy(input.getText().toString()))
                .show();
    }

    public static void showWindow(Context context, Runnable onChanged) {
        showNumber(context, R.string.player_magnet_window, MagnetSetting.getWindowPieces(), 4, 64, MagnetSetting::putWindowPieces, onChanged);
    }

    public static void showHttpAnnounces(Context context, Runnable onChanged) {
        showNumber(context, R.string.player_magnet_http_announces, MagnetSetting.getHttpAnnounces(), 10, 500, MagnetSetting::putHttpAnnounces, onChanged);
    }

    public static void showConnections(Context context, Runnable onChanged) {
        showNumber(context, R.string.player_magnet_connections, MagnetSetting.getConnections(), 50, 1000, MagnetSetting::putConnections, onChanged);
    }

    public static void showDownloadLimit(Context context, Runnable onChanged) {
        showNumber(context, R.string.player_magnet_download_limit, MagnetSetting.getDownloadLimitKb(), 0, 102400, MagnetSetting::putDownloadLimitKb, onChanged);
    }

    public static void showParseIdle(Context context, Runnable onChanged) {
        showNumber(context, R.string.player_magnet_parse_idle, MagnetSetting.getParseIdleMinutes(), 1, 30, MagnetSetting::putParseIdleMinutes, onChanged);
    }

    public static void showDownloadIdle(Context context, Runnable onChanged) {
        showNumber(context, R.string.player_magnet_download_idle, MagnetSetting.getDownloadIdleSeconds(), 10, 600, MagnetSetting::putDownloadIdleSeconds, onChanged);
    }

    private static void showNumber(Context context, int title, int current, int min, int max, java.util.function.IntConsumer put, Runnable onChanged) {
        EditText input = new EditText(context);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint(context.getString(R.string.player_magnet_param_hint, min, max));
        input.setText(String.valueOf(current));
        input.setSelection(input.getText().length());
        new MaterialAlertDialogBuilder(context).setTitle(title).setView(input)
                .setNegativeButton(R.string.dialog_negative, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    try {
                        put.accept(Integer.parseInt(input.getText().toString().trim()));
                    } catch (NumberFormatException ignored) {
                    }
                    onChanged.run();
                })
                .show();
    }
}
