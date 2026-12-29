package com.wxhelper.lite;

import android.app.Activity;
import android.os.Bundle;
import android.widget.ScrollView;
import android.widget.TextView;

public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scrollView = new ScrollView(this);
        TextView tv = new TextView(this);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);
        tv.setTextSize(15f);
        tv.setText(
                "微信助手 Lite v1.2.0 (LSPosed API 102)\n\n"
                        + "状态：模块已安装（默认不显示桌面图标）\n"
                        + "Xposed API：libxposed API 102 (minApiVersion=102, targetApiVersion=102)\n"
                        + "目标作用域：com.tencent.mm\n"
                        + "包含功能（均可在设置页独立开关）：\n"
                        + "1. 微信防撤回（拦截撤回并保留原消息，支持 {type} 自定义灰字提示并同步 :push 进程）\n"
                        + "2. 朋友圈动态长截图（仿 WX 长按动态拼接原图、进度提示，支持转发好友/朋友圈/系统分享）\n"
                        + "3. 朋友圈视频转发（长按纯视频或图文视频动态转发给好友，优先直取本地缓存）\n"
                        + "4. 聊天菜单净化（自定义隐藏聊天长按菜单中不常用的按钮）\n"
                        + "5. 语音转发（长按聊天语音点击「转发语音」，支持多选好友/群聊原生转发）\n"
                        + "6. 骰子 / 猜拳自定义（支持发送时弹窗现选或固定预设点数/手势）\n"
                        + "7. 底栏净化（支持隐藏「发现」「通讯录」或隐藏整个底栏并左右滑动切换）\n\n"
                        + "设置入口：打开「微信 -> 我 -> 设置 -> 微信助手 Lite」或首页右上角「＋」菜单\n\n"
                        + "使用说明：\n"
                        + "1. 在支持 API 102 的 LSPosed 管理器中启用「微信助手 Lite」。\n"
                        + "2. 确认作用域勾选「微信 (com.tencent.mm)」。\n"
                        + "3. 重启微信后即可使用。"
        );
        scrollView.addView(tv);
        setContentView(scrollView);
    }
}
