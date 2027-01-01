package com.RobinNotBad.BiliClient.activity.video.local;

import android.annotation.SuppressLint;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import com.RobinNotBad.BiliClient.R;
import com.RobinNotBad.BiliClient.activity.base.InstanceActivity;
import com.RobinNotBad.BiliClient.adapter.video.LocalVideoAdapter;
import com.RobinNotBad.BiliClient.model.LocalVideo;
import com.RobinNotBad.BiliClient.util.CenterThreadPool;
import com.RobinNotBad.BiliClient.util.FileUtil;
import com.RobinNotBad.BiliClient.util.MsgUtil;
import com.RobinNotBad.BiliClient.util.ReplyCacheUtil;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;

//本地列表
//2023-08-07

public class LocalListActivity extends InstanceActivity {

    private SwipeRefreshLayout swipeRefreshLayout;
    private RecyclerView recyclerView;
    private final ArrayList<LocalVideo> videoList = new ArrayList<>(10);
    private LocalVideoAdapter adapter;
    private TextView emptyTip;

    private int longClickPosition = -1;
    private long longClickTimestamp;
    private int replyLongClickPosition = -1;
    private long replyLongClickTimestamp;

    private boolean started;

    @SuppressLint("MissingInflatedId")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_simple_main_refresh);
        setMenuClick();

        recyclerView = findViewById(R.id.recyclerView);

        swipeRefreshLayout = findViewById(R.id.swipeRefreshLayout);
        swipeRefreshLayout.setOnRefreshListener(this::refresh);

        emptyTip = findViewById(R.id.emptyTip);

        TextView pageName = findViewById(R.id.pageName);
        pageName.setText("缓存");

        if (!FileUtil.checkStoragePermission()) {
            FileUtil.requestStoragePermission(this);
        }

        CenterThreadPool.run(() -> {
            runOnUiThread(() -> swipeRefreshLayout.setRefreshing(true));
            scan(FileUtil.getVideoDownloadPath());
            adapter = new LocalVideoAdapter(this, videoList);

            adapter.setOnLongClickListener(position -> {
                long timestamp = System.currentTimeMillis();
                if (longClickPosition == position && timestamp - longClickTimestamp < 4000) {
                    File file = new File(FileUtil.getVideoDownloadPath(), videoList.get(position).title);
                    CenterThreadPool.run(() -> FileUtil.deleteFolder(file));
                    MsgUtil.showMsg("删除成功");
                    videoList.remove(position);
                    adapter.notifyItemRemoved(position + 1);
                    adapter.notifyItemRangeChanged(position + 1, videoList.size() - position);
                    longClickPosition = -1;
                    checkEmpty();
                } else {
                    longClickPosition = position;
                    longClickTimestamp = timestamp;
                    MsgUtil.showMsg("再次长按删除");
                }
            });
            adapter.setOnReplyLongClickListener(position -> {
                long timestamp = System.currentTimeMillis();
                if (replyLongClickPosition == position && timestamp - replyLongClickTimestamp < 4000) {
                    LocalVideo item = videoList.get(position);
                    File folder = new File(FileUtil.getVideoDownloadPath(), item.title);
                    CenterThreadPool.run(() -> ReplyCacheUtil.deleteReplyCache(folder));
                    MsgUtil.showMsg("已清除评论缓存");
                    replyLongClickPosition = -1;
                    if (item.hasMedia) {
                        item.replyFile = null;
                        item.replyCount = 0;
                        item.size = 0;
                        for (int i = 0; i < item.videoFileList.size() && i < item.sizeList.size(); i++) {
                            item.size += item.sizeList.get(i);
                        }
                        adapter.notifyItemChanged(position + 1);
                    } else {
                        videoList.remove(position);
                        adapter.notifyItemRemoved(position + 1);
                        adapter.notifyItemRangeChanged(position + 1, videoList.size() - position);
                        checkEmpty();
                    }
                } else {
                    replyLongClickPosition = position;
                    replyLongClickTimestamp = timestamp;
                    MsgUtil.showMsg("再次长按清除该视频评论缓存");
                }
            });
            runOnUiThread(() -> {
                recyclerView.setLayoutManager(getLayoutManager());
                recyclerView.setAdapter(adapter);
                swipeRefreshLayout.setRefreshing(false);
                started = true;
            });
        });
    }

    private void scan(File folder) {
        File[] files = folder.listFiles();
        if (files == null)
            return;

        for (File video : files) {
            if (video.isDirectory()) {
                LocalVideo localVideo = new LocalVideo();
                localVideo.title = video.getName();
                localVideo.lastModified = video.lastModified();

                localVideo.cover = (new File(video, "cover.png")).toString();

                localVideo.pageList = new ArrayList<>();
                localVideo.danmakuFileList = new ArrayList<>();
                localVideo.videoFileList = new ArrayList<>();
                localVideo.sizeList = new ArrayList<>();

                File videoFile = new File(video, "video.mp4");
                File audioFile = new File(video, "audio.m4a"); // 仅音频文件
                File danmakuFile = new File(video, "danmaku.xml");
                File replyFile = ReplyCacheUtil.getReplyCacheFile(video);
                boolean hasReplyCache = replyFile != null && replyFile.exists() && replyFile.isFile() && replyFile.length() > 0;
                long replyCacheSize = 0;
                if (hasReplyCache) {
                    localVideo.replyFile = replyFile.getAbsolutePath();
                    ReplyCacheUtil.CacheMetadata meta = ReplyCacheUtil.readMetadataQuick(replyFile);
                    localVideo.replyCount = meta != null ? meta.cachedCount : 0;
                    replyCacheSize = ReplyCacheUtil.getReplyCacheTotalSize(video);
                    localVideo.lastModified = Math.max(localVideo.lastModified, replyFile.lastModified());
                }

                // 优先检查视频文件，其次检查音频文件
                File mediaFile = videoFile.exists() ? videoFile : (audioFile.exists() ? audioFile : null);

                if (mediaFile != null) {
                    localVideo.lastModified = Math.max(localVideo.lastModified, mediaFile.lastModified());
                    File mark = new File(video, ".DOWNLOADING");
                    if (mark.exists()) {
                        if (hasReplyCache) {
                            localVideo.hasMedia = false;
                            localVideo.sizeList.add(replyCacheSize);
                            localVideo.calcTotalSize();
                            videoList.add(localVideo);
                        }
                        continue;
                    }

                    localVideo.hasMedia = true;
                    localVideo.sizeList.add(mediaFile.length());
                    if (hasReplyCache) {
                        localVideo.sizeList.add(replyCacheSize);
                    }
                    localVideo.videoFileList.add(mediaFile.toString());
                    localVideo.danmakuFileList.add(danmakuFile.toString()); // 单集视频

                    localVideo.calcTotalSize();
                    videoList.add(localVideo);
                } else {
                    File[] pages = video.listFiles(); // 分页视频
                    if (pages != null) {
                        for (File page : pages) {
                            if (page.isDirectory()) {
                                String dirName = page.getName();
                                if (ReplyCacheUtil.REPLY_IMAGE_DIRNAME.equals(dirName)
                                        || ReplyCacheUtil.REPLY_IMAGE_TMP_DIRNAME.equals(dirName)
                                        || "subtitles".equals(dirName)) {
                                    continue;
                                }
                                File mark = new File(page, ".DOWNLOADING");
                                if (mark.exists())
                                    continue;

                                File pageVideoFile = new File(page, "video.mp4");
                                File pageAudioFile = new File(page, "audio.m4a"); // 仅音频文件
                                File pageDanmakuFile = new File(page, "danmaku.xml");

                                // 优先检查视频文件，其次检查音频文件
                                File pageMediaFile = pageVideoFile.exists() ? pageVideoFile
                                        : (pageAudioFile.exists() ? pageAudioFile : null);

                                if (pageMediaFile != null) {
                                    localVideo.lastModified = Math.max(localVideo.lastModified, pageMediaFile.lastModified());
                                    localVideo.pageList.add(page.getName());
                                    localVideo.sizeList.add(pageMediaFile.length());
                                    localVideo.videoFileList.add(pageMediaFile.toString());
                                    localVideo.danmakuFileList.add(pageDanmakuFile.toString());
                                }
                            }
                        }
                        if (!localVideo.videoFileList.isEmpty()) {
                            localVideo.hasMedia = true;
                            if (hasReplyCache) {
                                localVideo.sizeList.add(replyCacheSize);
                            }
                            localVideo.calcTotalSize();
                            videoList.add(localVideo);
                        } else if (hasReplyCache) {
                            localVideo.hasMedia = false;
                            localVideo.sizeList.add(replyCacheSize);
                            localVideo.calcTotalSize();
                            videoList.add(localVideo);
                        }
                    } else if (hasReplyCache) {
                        localVideo.hasMedia = false;
                        localVideo.sizeList.add(replyCacheSize);
                        localVideo.calcTotalSize();
                        videoList.add(localVideo);
                    }
                }
            }
        }
        Collections.sort(videoList, (a, b) -> Long.compare(b.lastModified, a.lastModified));
        checkEmpty();
    }

    private void checkEmpty() {
        runOnUiThread(() -> {
            if (videoList.isEmpty() && emptyTip != null) {
                emptyTip.setVisibility(View.VISIBLE);
            } else {
                if (emptyTip != null) {
                    emptyTip.setVisibility(View.GONE);
                }
            }
        });
    }

    @SuppressLint("NotifyDataSetChanged")
    public void refresh() {
        if (started)
            CenterThreadPool.run(() -> {
                runOnUiThread(() -> swipeRefreshLayout.setRefreshing(true));
                videoList.clear();
                scan(FileUtil.getVideoDownloadPath());
                runOnUiThread(() -> {
                    adapter.notifyDataSetChanged();
                    swipeRefreshLayout.setRefreshing(false);
                });
            });
    }
}