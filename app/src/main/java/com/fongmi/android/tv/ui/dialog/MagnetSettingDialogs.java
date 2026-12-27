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
}
