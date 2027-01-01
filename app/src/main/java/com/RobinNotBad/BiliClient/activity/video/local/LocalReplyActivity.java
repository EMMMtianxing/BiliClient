package com.RobinNotBad.BiliClient.activity.video.local;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.DisplayMetrics;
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
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Locale;

/**
 * 本地离线评论区查看页面（显示缓存的热门排序前50条评论）
 */
public class LocalReplyActivity extends RefreshListActivity {

    private String replyFilePath;
    private final ArrayList<Reply> replyList = new ArrayList<>();
    private ReplyAdapter replyAdapter;

    @SuppressLint("MissingInflatedId")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        force_single_column = true;
        super.onCreate(savedInstanceState);

        setPageName("离线评论");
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
        if (TextUtils.isEmpty(replyFilePath)) {
            MsgUtil.showMsg("未找到评论缓存文件");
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
                ReplyCacheUtil.CachedReplyData data = ReplyCacheUtil.loadCachedReplies(new File(replyFilePath));
                ReplyCacheUtil.CacheMetadata meta = data.metadata;
                String headerText = buildHeaderText(meta, data.replies.size());

                runOnUiThread(() -> {
                    replyList.clear();
                    replyList.addAll(data.replies);

                    if (replyList.isEmpty()) {
                        if (emptyView != null) emptyView.setText("该视频暂无已缓存评论");
                        showEmptyView();
                    } else {
                        hideEmptyView();
                        if (replyAdapter == null) {
                            replyAdapter = new ReplyAdapter(
                                    this, replyList,
                                    meta != null ? meta.aid : 0,
                                    0,
                                    ReplyApi.REPLY_TYPE_VIDEO,
                                    3,
                                    meta != null ? meta.upMid : -1);
                            replyAdapter.isOffline = true;
                            replyAdapter.offlineReplyFile = replyFilePath;
                            replyAdapter.offlineHeaderText = headerText;
                            replyAdapter.count = meta != null ? meta.totalCount : replyList.size();
                            setAdapter(replyAdapter);
                        } else {
                            replyAdapter.offlineHeaderText = headerText;
                            replyAdapter.notifyDataSetChanged();
                        }
                    }
                    setRefreshing(false);
                });
            } catch (Exception e) {
                e.printStackTrace();
                runOnUiThread(() -> {
                    MsgUtil.showMsg("读取评论缓存失败：" + e.getMessage());
                    if (emptyView != null) emptyView.setText("读取评论缓存失败");
                    showEmptyView();
                    setRefreshing(false);
                });
            }
        });
    }

    private String buildHeaderText(ReplyCacheUtil.CacheMetadata meta, int loadedCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("热门前").append(loadedCount).append("条评论");
        if (meta != null && meta.totalCount > loadedCount) {
            sb.append("（原共").append(meta.totalCount).append("条）");
        }
        if (meta != null) {
            if (meta.cachedChildTotal > 0 || meta.cachedImageCount > 0 || meta.skippedImageCount > 0) {
                sb.append("\n");
                boolean needSep = false;
                if (meta.cachedChildTotal > 0) {
                    sb.append("楼中楼 ").append(meta.cachedChildTotal).append("条");
                    needSep = true;
                }
                if (meta.cachedImageCount > 0 || meta.skippedImageCount > 0) {
                    if (needSep) sb.append(" · ");
                    sb.append("配图 ").append(meta.cachedImageCount).append("张");
                    if (meta.skippedImageCount > 0) {
                        sb.append("(跳过").append(meta.skippedImageCount).append("张大图)");
                    }
                }
            }
            if (meta.cachedTime > 0) {
                String timeStr = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.SIMPLIFIED_CHINESE)
                        .format(meta.cachedTime);
                sb.append("\n缓存于 ").append(timeStr);
            }
        }
        return sb.toString();
    }
}
