package com.RobinNotBad.BiliClient.activity.video.local;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Pair;
import android.view.Display;
import android.view.WindowManager;

import com.RobinNotBad.BiliClient.activity.base.RefreshListActivity;
import com.RobinNotBad.BiliClient.adapter.ReplyAdapter;
import com.RobinNotBad.BiliClient.api.ReplyApi;
import com.RobinNotBad.BiliClient.model.Reply;
import com.RobinNotBad.BiliClient.util.CenterThreadPool;
import com.RobinNotBad.BiliClient.util.MsgUtil;
import com.RobinNotBad.BiliClient.util.ReplyCacheUtil;
import com.RobinNotBad.BiliClient.util.SharedPreferencesUtil;

import java.io.File;
import java.util.ArrayList;

/**
 * 本地离线评论详情页（展示单条根评论及其全部已缓存的楼中楼回复）
 */
public class LocalReplyInfoActivity extends RefreshListActivity {

    private String replyFilePath;
    private long targetRpid;
    private long upMid;
    private final ArrayList<Reply> replyList = new ArrayList<>();
    private ReplyAdapter replyAdapter;

    @SuppressLint("MissingInflatedId")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        force_single_column = true;
        super.onCreate(savedInstanceState);

        setPageName("离线楼中楼");
        setTopbarExit();

        if (SharedPreferencesUtil.getBoolean("ui_landscape", false)) {
            WindowManager windowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            Display display = windowManager.getDefaultDisplay();
            DisplayMetrics metrics = new DisplayMetrics();
            if (Build.VERSION.SDK_INT >= 17) display.getRealMetrics(metrics);
            else display.getMetrics(metrics);
            int paddings = metrics.widthPixels / 6;
            recyclerView.setPadding(paddings, 0, paddings, 0);
        }

        replyFilePath = getIntent().getStringExtra("replyFile");
        targetRpid = getIntent().getLongExtra("rpid", 0);
        upMid = getIntent().getLongExtra("up_mid", -1);

        if (TextUtils.isEmpty(replyFilePath) || targetRpid <= 0) {
            MsgUtil.showMsg("评论参数缺失");
            finish();
            return;
        }

        setOnRefreshListener(this::loadFromDisk);
        loadFromDisk();
    }

    @SuppressLint("NotifyDataSetChanged")
    private void loadFromDisk() {
        setRefreshing(true);
        CenterThreadPool.run(() -> {
            try {
                Pair<ReplyCacheUtil.CacheMetadata, Reply> result =
                        ReplyCacheUtil.loadSingleCachedRootReply(new File(replyFilePath), targetRpid);
                ReplyCacheUtil.CacheMetadata meta = result.first;
                Reply rootReply = result.second;

                if (rootReply == null) {
                    runOnUiThread(() -> {
                        MsgUtil.showMsg("未找到该条缓存评论");
                        setRefreshing(false);
                        finish();
                    });
                    return;
                }

                ArrayList<Reply> children = (rootReply.cachedChildList != null && !rootReply.cachedChildList.isEmpty())
                        ? rootReply.cachedChildList
                        : rootReply.childMsgList;
                int cachedChildCount = children != null ? children.size() : 0;

                String headerText = "已缓存 " + cachedChildCount + " 条楼中楼回复";
                if (rootReply.childCount > cachedChildCount) {
                    headerText += "（原共 " + rootReply.childCount + " 条）";
                }
                String finalHeaderText = headerText;
                long effectiveUpMid = upMid != -1 ? upMid : (meta != null ? meta.upMid : -1);

                runOnUiThread(() -> {
                    replyList.clear();
                    replyList.add(rootReply);
                    if (children != null) {
                        replyList.addAll(children);
                    }

                    if (replyAdapter == null) {
                        replyAdapter = new ReplyAdapter(
                                this, replyList,
                                meta != null ? meta.aid : rootReply.oid,
                                targetRpid,
                                ReplyApi.REPLY_TYPE_VIDEO,
                                0,
                                effectiveUpMid);
                        replyAdapter.isDetail = true;
                        replyAdapter.isOffline = true;
                        replyAdapter.offlineReplyFile = replyFilePath;
                        replyAdapter.offlineHeaderText = finalHeaderText;
                        setAdapter(replyAdapter);
                    } else {
                        replyAdapter.offlineHeaderText = finalHeaderText;
                        replyAdapter.notifyDataSetChanged();
                    }
                    setRefreshing(false);
                });
            } catch (Exception e) {
                e.printStackTrace();
                runOnUiThread(() -> {
                    MsgUtil.showMsg("读取楼中楼失败：" + e.getMessage());
                    setRefreshing(false);
                });
            }
        });
    }
}
