package com.RobinNotBad.BiliClient.util;

import android.text.TextUtils;
import android.util.Pair;

import com.RobinNotBad.BiliClient.BiliTerminal;
import com.RobinNotBad.BiliClient.activity.base.InstanceActivity;
import com.RobinNotBad.BiliClient.activity.video.local.LocalListActivity;
import com.RobinNotBad.BiliClient.api.ReplyApi;
import com.RobinNotBad.BiliClient.model.Reply;
import com.RobinNotBad.BiliClient.model.VideoInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 评论区本地离线缓存工具
 * 缓存热门排序（mode=3）前50条根评论（不足50条则有多少缓存多少），
 * 包含评论元数据、楼中楼回复（每条根评论最多缓存20条）及受体积限制的评论配图。
 */
public class ReplyCacheUtil {

    public static final int CACHE_VERSION = 1;
    public static final String REPLY_CACHE_FILENAME = "replies.json";
    public static final String REPLY_CACHE_TMP_FILENAME = "replies.json.tmp";
    public static final String REPLY_META_FILENAME = "replies_meta.json";
    public static final String REPLY_IMAGE_DIRNAME = "reply_images";
    public static final String REPLY_IMAGE_TMP_DIRNAME = "reply_images_tmp";

    /** 热门排序默认最多缓存的根评论数 */
    public static final int MAX_ROOT_REPLIES = 50;
    /** 允许配置的最大根评论数上限 */
    private static final int MAX_ALLOWED_ROOT_REPLIES = 200;
    /** 每条根评论最多缓存的楼中楼条数 */
    public static final int MAX_CHILD_REPLIES_PER_ROOT = 20;
    /** 单张评论配图默认最大体积：512 KB，超过则跳过不缓存 */
    public static final long MAX_SINGLE_IMAGE_BYTES = 512 * 1024;
    /** 单个视频所有评论配图默认总预算：5 MB，超出后剩余配图跳过 */
    public static final long MAX_TOTAL_IMAGES_BYTES = 5 * 1024 * 1024;
    /** 仅缓存评论时封面图体积上限：512 KB */
    private static final long MAX_COVER_IMAGE_BYTES = 512 * 1024;
    /** 楼中楼请求间隔（毫秒），避免触发风控 */
    private static final long CHILD_FETCH_DELAY_MS = 100;

    public static boolean isReplyCacheEnabled() {
        return SharedPreferencesUtil.getBoolean(SharedPreferencesUtil.REPLY_CACHE_ENABLE, true);
    }

    public static int getMaxRootReplies() {
        int val = SharedPreferencesUtil.getInt(SharedPreferencesUtil.REPLY_CACHE_MAX_COUNT, MAX_ROOT_REPLIES);
        if (val < 1) return 1;
        return Math.min(val, MAX_ALLOWED_ROOT_REPLIES);
    }

    public static boolean isChildCacheEnabled() {
        return SharedPreferencesUtil.getBoolean(SharedPreferencesUtil.REPLY_CACHE_CHILD_ENABLE, true);
    }

    public static boolean isImageCacheEnabled() {
        return SharedPreferencesUtil.getBoolean(SharedPreferencesUtil.REPLY_CACHE_IMAGE_ENABLE, true);
    }

    public static long getMaxSingleImageBytes() {
        int kb = SharedPreferencesUtil.getInt(SharedPreferencesUtil.REPLY_CACHE_MAX_IMAGE_KB, (int) (MAX_SINGLE_IMAGE_BYTES / 1024));
        if (kb <= 0) return Long.MAX_VALUE;
        return kb * 1024L;
    }

    public static long getMaxTotalImagesBytes(long singleImageLimit) {
        if (singleImageLimit == Long.MAX_VALUE) {
            return 20L * 1024 * 1024;
        }
        return Math.max(MAX_TOTAL_IMAGES_BYTES, singleImageLimit * 10L);
    }

    private static final Set<Long> cachingAids = Collections.synchronizedSet(new HashSet<>());

    public static class CacheMetadata {
        public int version;
        public long aid;
        public String bvid = "";
        public String title = "";
        public long upMid = -1;
        public int totalCount;
        public int cachedCount;
        public int cachedChildTotal;
        public int cachedImageCount;
        public int skippedImageCount;
        public long cachedTime;
        public int sort = 3;

        public static CacheMetadata fromJson(JSONObject root) {
            CacheMetadata meta = new CacheMetadata();
            if (root == null) return meta;
            meta.version = root.optInt("version", 1);
            meta.aid = root.optLong("aid", 0);
            meta.bvid = root.optString("bvid", "");
            meta.title = root.optString("title", "");
            meta.upMid = root.optLong("up_mid", -1);
            meta.totalCount = root.optInt("total_count", 0);
            meta.cachedCount = root.optInt("cached_count", 0);
            meta.cachedChildTotal = root.optInt("cached_child_total", 0);
            meta.cachedImageCount = root.optInt("cached_image_count", 0);
            meta.skippedImageCount = root.optInt("skipped_image_count", 0);
            meta.cachedTime = root.optLong("cached_time", 0);
            meta.sort = root.optInt("sort", 3);
            return meta;
        }
    }

    public static class CachedReplyData {
        public CacheMetadata metadata;
        public ArrayList<Reply> replies = new ArrayList<>();
    }

    public interface ProgressCallback {
        void onProgress(String stageText);

        void onSuccess(CacheMetadata metadata);

        void onError(String message);
    }

    private static class ImageBudget {
        long usedBytes = 0;
        int cachedCount = 0;
        int skippedCount = 0;
    }

    public static boolean isCaching(long aid) {
        return cachingAids.contains(aid);
    }

    public static File getReplyCacheFile(File videoFolder) {
        if (videoFolder == null) return null;
        return new File(videoFolder, REPLY_CACHE_FILENAME);
    }

    public static File getReplyImageDir(File videoFolder) {
        if (videoFolder == null) return null;
        return new File(videoFolder, REPLY_IMAGE_DIRNAME);
    }

    public static boolean hasCachedReplies(File videoFolder) {
        File file = getReplyCacheFile(videoFolder);
        return file != null && file.exists() && file.isFile() && file.length() > 0;
    }

    /**
     * 检查视频目录中是否存在已下载的媒体文件（单集或多集）
     */
    public static boolean hasMediaInFolder(File videoFolder) {
        if (videoFolder == null || !videoFolder.exists() || !videoFolder.isDirectory()) return false;
        if (new File(videoFolder, "video.mp4").exists() || new File(videoFolder, "audio.m4a").exists()) {
            return true;
        }
        File[] children = videoFolder.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory() && !REPLY_IMAGE_DIRNAME.equals(child.getName())
                        && !REPLY_IMAGE_TMP_DIRNAME.equals(child.getName())
                        && !"subtitles".equals(child.getName())) {
                    if (new File(child, "video.mp4").exists() || new File(child, "audio.m4a").exists()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static long getReplyCacheTotalSize(File videoFolder) {
        if (videoFolder == null || !videoFolder.exists()) return 0;
        long total = 0;
        File jsonFile = getReplyCacheFile(videoFolder);
        if (jsonFile != null && jsonFile.exists()) total += jsonFile.length();
        File metaFile = new File(videoFolder, REPLY_META_FILENAME);
        if (metaFile.exists()) total += metaFile.length();
        File imgDir = getReplyImageDir(videoFolder);
        if (imgDir != null && imgDir.exists()) total += FileUtil.getFolderSize(imgDir);
        return total;
    }

    public static CacheMetadata readMetadataQuick(File replyFile) {
        if (replyFile == null || !replyFile.exists() || !replyFile.isFile()) return null;
        try {
            // 优先读取轻量的 replies_meta.json（仅数百字节），避免扫描列表时解析整份评论大JSON
            File parent = replyFile.getParentFile();
            if (parent != null) {
                File metaFile = new File(parent, REPLY_META_FILENAME);
                if (metaFile.exists() && metaFile.isFile() && metaFile.length() > 0) {
                    String metaContent = FileUtil.readString(metaFile);
                    if (!TextUtils.isEmpty(metaContent)) {
                        return CacheMetadata.fromJson(new JSONObject(metaContent));
                    }
                }
            }
            String content = FileUtil.readString(replyFile);
            if (TextUtils.isEmpty(content)) return null;
            JSONObject root = new JSONObject(content);
            return CacheMetadata.fromJson(root);
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }
    }

    /**
     * 异步缓存视频热门排序前50条评论（不足50条则有多少缓存多少），含元数据、楼中楼和限体积配图。
     */
    public static void cacheVideoRepliesAsync(VideoInfo videoInfo, ProgressCallback callback) {
        if (videoInfo == null) {
            if (callback != null) callback.onError("视频信息为空");
            return;
        }
        if (!cachingAids.add(videoInfo.aid)) {
            MsgUtil.showMsg("正在缓存该视频评论区，请稍候");
            return;
        }

        CenterThreadPool.run(() -> {
            File videoFolder = FileUtil.getVideoDownloadPath(videoInfo.title, null);
            File tmpImageDir = new File(videoFolder, REPLY_IMAGE_TMP_DIRNAME);
            File tmpJsonFile = new File(videoFolder, REPLY_CACHE_TMP_FILENAME);
            try {
                if (!videoFolder.exists() && !videoFolder.mkdirs()) {
                    throw new IOException("无法创建缓存目录");
                }

                notifyProgress(callback, "正在拉取热门评论...");
                MsgUtil.showMsg("开始缓存热门评论区...");

                // 1. 拉取热门排序（mode=3）前N条根评论（默认50条，不足则有多少缓存多少，去重）
                int maxRootReplies = getMaxRootReplies();
                int maxFetchPages = Math.max(6, (maxRootReplies / 15) + 3);
                boolean cacheChildren = isChildCacheEnabled();
                boolean cacheImages = isImageCacheEnabled();
                long singleImageLimit = getMaxSingleImageBytes();
                long totalImageBudget = getMaxTotalImagesBytes(singleImageLimit);

                Map<Long, JSONObject> rootMap = new LinkedHashMap<>();
                String pagination = "";
                boolean firstPageFailed = false;

                for (int page = 0; page < maxFetchPages && rootMap.size() < maxRootReplies; page++) {
                    List<JSONObject> pageRawList = new ArrayList<>();
                    Pair<Integer, String> state = ReplyApi.getRepliesLazyRaw(
                            videoInfo.aid, pagination, ReplyApi.REPLY_TYPE_VIDEO, 3, pageRawList);
                    int code = state.first;
                    pagination = state.second;

                    if (code == -1) {
                        if (page == 0 && rootMap.isEmpty()) {
                            firstPageFailed = true;
                        }
                        break;
                    }

                    for (JSONObject item : pageRawList) {
                        long rpid = item.optLong("rpid", -1);
                        if (rpid > 0 && !rootMap.containsKey(rpid)) {
                            rootMap.put(rpid, item);
                            if (rootMap.size() >= maxRootReplies) {
                                break;
                            }
                        }
                    }

                    notifyProgress(callback, "已拉取评论 " + rootMap.size() + " 条...");
                    if (code == 1 || TextUtils.isEmpty(pagination)) {
                        break;
                    }
                }

                if (firstPageFailed) {
                    throw new IOException("获取热门评论失败，请检查网络或稍后重试");
                }

                List<JSONObject> rootReplies = new ArrayList<>(rootMap.values());

                // 2. 补全封面图（如果用户尚未下载视频，仅缓存评论区时也能在本地缓存页显示封面）
                File coverFile = new File(videoFolder, "cover.png");
                if (!coverFile.exists() && !TextUtils.isEmpty(videoInfo.cover)) {
                    downloadImageWithLimit(GlideUtil.url(videoInfo.cover), coverFile, MAX_COVER_IMAGE_BYTES);
                }

                // 3. 拉取每条根评论的楼中楼
                int totalChildrenCached = 0;
                int rootTotal = rootReplies.size();
                for (int i = 0; i < rootTotal; i++) {
                    JSONObject rootJson = rootReplies.get(i);
                    long rpid = rootJson.optLong("rpid", 0);
                    int rcount = rootJson.optInt("rcount", 0);

                    Map<Long, JSONObject> childMap = new LinkedHashMap<>();
                    JSONArray previewChildren = rootJson.optJSONArray("replies");
                    if (previewChildren != null) {
                        for (int j = 0; j < previewChildren.length(); j++) {
                            JSONObject child = previewChildren.optJSONObject(j);
                            if (child != null) {
                                long crpid = child.optLong("rpid", -1);
                                if (crpid > 0) childMap.put(crpid, child);
                            }
                        }
                    }

                    if (cacheChildren && rcount > childMap.size() && rpid > 0) {
                        notifyProgress(callback, "缓存楼中楼 " + (i + 1) + "/" + rootTotal);
                        try {
                            List<JSONObject> fetchedChildren = new ArrayList<>();
                            int res = ReplyApi.getChildRepliesRaw(
                                    videoInfo.aid, rpid, 1, MAX_CHILD_REPLIES_PER_ROOT,
                                    ReplyApi.REPLY_TYPE_VIDEO, fetchedChildren);
                            if (res != -1 && !fetchedChildren.isEmpty()) {
                                Map<Long, JSONObject> merged = new LinkedHashMap<>();
                                for (JSONObject child : fetchedChildren) {
                                    long crpid = child.optLong("rpid", -1);
                                    if (crpid > 0 && !merged.containsKey(crpid)) {
                                        merged.put(crpid, child);
                                        if (merged.size() >= MAX_CHILD_REPLIES_PER_ROOT) break;
                                    }
                                }
                                // 若拉取结果为空则保留预览，否则使用完整楼中楼顺序
                                childMap = merged;
                            }
                        } catch (Exception ignored) {
                            // 单个楼中楼拉取失败时回退保留原预览子评论，不中断整体缓存
                        }
                        if (i + 1 < rootTotal) {
                            try {
                                Thread.sleep(CHILD_FETCH_DELAY_MS);
                            } catch (InterruptedException ignored) {
                            }
                        }
                    }

                    JSONArray cachedChildrenArr = new JSONArray();
                    for (JSONObject child : childMap.values()) {
                        cachedChildrenArr.put(child);
                    }
                    rootJson.put("_cached_children", cachedChildrenArr);
                    totalChildrenCached += cachedChildrenArr.length();
                }

                // 4. 下载评论配图（含单张上限与总预算，体积过大则跳过）
                if (tmpImageDir.exists()) FileUtil.deleteFolder(tmpImageDir);
                ImageBudget budget = new ImageBudget();
                if (cacheImages) {
                    for (int i = 0; i < rootTotal; i++) {
                        JSONObject rootJson = rootReplies.get(i);
                        notifyProgress(callback, "缓存配图 " + (i + 1) + "/" + rootTotal);
                        cachePicturesForReply(rootJson, tmpImageDir, budget, singleImageLimit, totalImageBudget);

                        JSONArray cachedChildrenArr = rootJson.optJSONArray("_cached_children");
                        if (cachedChildrenArr != null) {
                            for (int j = 0; j < cachedChildrenArr.length(); j++) {
                                JSONObject childJson = cachedChildrenArr.optJSONObject(j);
                                if (childJson != null) {
                                    cachePicturesForReply(childJson, tmpImageDir, budget, singleImageLimit, totalImageBudget);
                                }
                            }
                        }
                    }
                }

                // 5. 组装并原子写入 replies.json
                long upMid = (videoInfo.staff != null && !videoInfo.staff.isEmpty())
                        ? videoInfo.staff.get(0).mid : -1;
                int totalReplyCount = videoInfo.stats != null ? videoInfo.stats.reply : rootTotal;

                JSONArray finalRepliesArr = new JSONArray();
                for (JSONObject rootJson : rootReplies) {
                    finalRepliesArr.put(rootJson);
                }

                long now = System.currentTimeMillis();
                JSONObject cacheRoot = new JSONObject();
                cacheRoot.put("version", CACHE_VERSION);
                cacheRoot.put("aid", videoInfo.aid);
                cacheRoot.put("bvid", videoInfo.bvid != null ? videoInfo.bvid : "");
                cacheRoot.put("title", videoInfo.title != null ? videoInfo.title : "");
                cacheRoot.put("up_mid", upMid);
                cacheRoot.put("total_count", totalReplyCount);
                cacheRoot.put("cached_count", rootTotal);
                cacheRoot.put("cached_child_total", totalChildrenCached);
                cacheRoot.put("cached_image_count", budget.cachedCount);
                cacheRoot.put("skipped_image_count", budget.skippedCount);
                cacheRoot.put("cached_time", now);
                cacheRoot.put("sort", 3);
                cacheRoot.put("replies", finalRepliesArr);

                if (!FileUtil.writeString(tmpJsonFile, cacheRoot.toString())) {
                    throw new IOException("写入评论缓存文件失败");
                }

                // 替换旧配图目录
                File finalImageDir = getReplyImageDir(videoFolder);
                if (finalImageDir.exists()) FileUtil.deleteFolder(finalImageDir);
                if (tmpImageDir.exists()) {
                    if (!tmpImageDir.renameTo(finalImageDir)) {
                        // 如果 renameTo 失败，回退清理并忽略极端文件系统限制
                        FileUtil.deleteFolder(tmpImageDir);
                    }
                }

                // 替换旧 JSON 文件
                File finalJsonFile = getReplyCacheFile(videoFolder);
                if (finalJsonFile.exists()) finalJsonFile.delete();
                if (!tmpJsonFile.renameTo(finalJsonFile)) {
                    throw new IOException("保存评论缓存文件失败");
                }

                // 写入轻量元数据索引 replies_meta.json，加速本地缓存列表扫描
                JSONObject metaOnly = new JSONObject();
                metaOnly.put("version", CACHE_VERSION);
                metaOnly.put("aid", videoInfo.aid);
                metaOnly.put("bvid", videoInfo.bvid != null ? videoInfo.bvid : "");
                metaOnly.put("title", videoInfo.title != null ? videoInfo.title : "");
                metaOnly.put("up_mid", upMid);
                metaOnly.put("total_count", totalReplyCount);
                metaOnly.put("cached_count", rootTotal);
                metaOnly.put("cached_child_total", totalChildrenCached);
                metaOnly.put("cached_image_count", budget.cachedCount);
                metaOnly.put("skipped_image_count", budget.skippedCount);
                metaOnly.put("cached_time", now);
                metaOnly.put("sort", 3);
                FileUtil.writeString(new File(videoFolder, REPLY_META_FILENAME), metaOnly.toString());

                CacheMetadata meta = CacheMetadata.fromJson(cacheRoot);
                refreshLocalListIfVisible();

                String summary = buildSummaryMessage(meta);
                MsgUtil.showMsgLong(summary);
                if (callback != null) callback.onSuccess(meta);
            } catch (Exception e) {
                e.printStackTrace();
                if (tmpJsonFile.exists()) tmpJsonFile.delete();
                if (tmpImageDir.exists()) FileUtil.deleteFolder(tmpImageDir);
                String errMsg = e.getMessage() != null ? e.getMessage() : "评论缓存失败";
                MsgUtil.showMsg("评论缓存失败：" + errMsg);
                if (callback != null) callback.onError(errMsg);
            } finally {
                cachingAids.remove(videoInfo.aid);
            }
        });
    }

    private static void cachePicturesForReply(JSONObject replyJson, File tmpImageDir, ImageBudget budget,
                                              long singleImageLimit, long totalImageBudget) throws JSONException {
        JSONObject content = replyJson.optJSONObject("content");
        if (content == null || content.isNull("pictures")) return;
        JSONArray pictures = content.optJSONArray("pictures");
        if (pictures == null || pictures.length() == 0) return;

        long rpid = replyJson.optLong("rpid", System.nanoTime());
        JSONArray localPics = new JSONArray();
        int skippedForThisReply = 0;

        for (int idx = 0; idx < pictures.length(); idx++) {
            JSONObject picObj = pictures.optJSONObject(idx);
            if (picObj == null) continue;
            String imgSrc = picObj.optString("img_src", "");
            if (TextUtils.isEmpty(imgSrc)) continue;

            // 先检查剩余总预算
            if (budget.usedBytes >= totalImageBudget) {
                skippedForThisReply++;
                budget.skippedCount++;
                continue;
            }

            String requestUrl = GlideUtil.url_hq(imgSrc);
            String ext = guessImageExt(requestUrl);
            String fileName = "img_" + rpid + "_" + idx + ext;
            if (!tmpImageDir.exists() && !tmpImageDir.mkdirs()) {
                skippedForThisReply++;
                budget.skippedCount++;
                continue;
            }

            File targetFile = new File(tmpImageDir, fileName);
            long remainingBudget = totalImageBudget - budget.usedBytes;
            long effectiveLimit = Math.min(singleImageLimit, remainingBudget);

            long savedBytes = downloadImageWithLimit(requestUrl, targetFile, effectiveLimit);
            if (savedBytes > 0) {
                budget.usedBytes += savedBytes;
                budget.cachedCount++;
                localPics.put(REPLY_IMAGE_DIRNAME + "/" + fileName);
            } else {
                // savedBytes == -2 表示超出体积限制，-1 表示网络/写入失败
                if (savedBytes == -2) {
                    skippedForThisReply++;
                    budget.skippedCount++;
                }
            }
        }

        if (localPics.length() > 0) {
            replyJson.put("_local_pictures", localPics);
        }
        if (skippedForThisReply > 0) {
            replyJson.put("_skipped_picture_count", skippedForThisReply);
        }
    }

    /**
     * 下载图片并严格限制体积。
     *
     * @return >0: 实际写入字节数；-2: 体积超限被跳过；-1: 下载或写入失败
     */
    private static long downloadImageWithLimit(String url, File targetFile, long maxBytes) {
        if (TextUtils.isEmpty(url) || targetFile == null || maxBytes <= 0) return -1;
        Response response = null;
        InputStream inputStream = null;
        FileOutputStream fos = null;
        try {
            response = NetWorkUtil.get(url);
            if (response == null || !response.isSuccessful()) return -1;
            ResponseBody body = response.body();
            if (body == null) return -1;

            long contentLength = body.contentLength();
            if (contentLength > maxBytes) {
                return -2;
            }

            inputStream = body.byteStream();
            int initCap = contentLength > 0 ? (int) Math.min(contentLength, 256 * 1024) : 16 * 1024;
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(initCap);
            byte[] chunk = new byte[8192];
            long total = 0;
            int read;
            while ((read = inputStream.read(chunk)) != -1) {
                total += read;
                if (total > maxBytes) {
                    return -2;
                }
                buffer.write(chunk, 0, read);
            }

            if (total <= 0) return -1;

            File parent = targetFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) return -1;

            fos = new FileOutputStream(targetFile);
            buffer.writeTo(fos);
            fos.flush();
            return total;
        } catch (Exception e) {
            if (targetFile.exists()) targetFile.delete();
            return -1;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Exception ignored) {
                }
            }
            if (inputStream != null) {
                try {
                    inputStream.close();
                } catch (Exception ignored) {
                }
            }
            if (response != null) {
                try {
                    if (response.body() != null) response.body().close();
                    response.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String guessImageExt(String url) {
        if (TextUtils.isEmpty(url)) return ".img";
        String lower = url.toLowerCase(Locale.ROOT);
        int q = lower.indexOf('?');
        if (q >= 0) lower = lower.substring(0, q);
        if (lower.endsWith(".webp")) return ".webp";
        if (lower.endsWith(".png")) return ".png";
        if (lower.endsWith(".gif")) return ".gif";
        if (lower.endsWith(".jpeg")) return ".jpeg";
        if (lower.endsWith(".jpg")) return ".jpg";
        return ".jpg";
    }

    private static String buildSummaryMessage(CacheMetadata meta) {
        StringBuilder sb = new StringBuilder();
        sb.append("评论缓存完成：").append(meta.cachedCount).append("条热门评论");
        if (meta.cachedChildTotal > 0) {
            sb.append("，").append(meta.cachedChildTotal).append("条楼中楼");
        }
        if (meta.cachedImageCount > 0 || meta.skippedImageCount > 0) {
            sb.append("，").append(meta.cachedImageCount).append("张配图");
            if (meta.skippedImageCount > 0) {
                sb.append("（跳过").append(meta.skippedImageCount).append("张大图）");
            }
        }
        return sb.toString();
    }

    private static void notifyProgress(ProgressCallback callback, String stage) {
        if (callback != null) callback.onProgress(stage);
    }

    private static void refreshLocalListIfVisible() {
        InstanceActivity instance = BiliTerminal.getInstanceActivityOnTop();
        if (instance instanceof LocalListActivity && !instance.isDestroyed()) {
            ((LocalListActivity) instance).refresh();
        }
    }

    /**
     * 从本地 replies.json 加载完整的离线评论列表
     */
    public static CachedReplyData loadCachedReplies(File replyFile) throws JSONException, IOException {
        if (replyFile == null || !replyFile.exists()) {
            throw new IOException("评论缓存文件不存在");
        }
        String content = FileUtil.readString(replyFile);
        if (TextUtils.isEmpty(content)) {
            throw new IOException("评论缓存文件为空");
        }
        JSONObject root = new JSONObject(content);
        CachedReplyData data = new CachedReplyData();
        data.metadata = CacheMetadata.fromJson(root);

        File cacheFolder = replyFile.getParentFile();
        JSONArray repliesArr = root.optJSONArray("replies");
        if (repliesArr != null) {
            for (int i = 0; i < repliesArr.length(); i++) {
                JSONObject item = repliesArr.optJSONObject(i);
                if (item != null) {
                    try {
                        data.replies.add(new Reply(true, item, true, cacheFolder));
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return data;
    }

    /**
     * 从本地 replies.json 读取单条根评论及其全部已缓存楼中楼（用于离线评论详情页）
     */
    public static Pair<CacheMetadata, Reply> loadSingleCachedRootReply(File replyFile, long targetRpid) throws JSONException, IOException {
        if (replyFile == null || !replyFile.exists()) {
            throw new IOException("评论缓存文件不存在");
        }
        String content = FileUtil.readString(replyFile);
        if (TextUtils.isEmpty(content)) {
            throw new IOException("评论缓存文件为空");
        }
        JSONObject root = new JSONObject(content);
        CacheMetadata meta = CacheMetadata.fromJson(root);
        File cacheFolder = replyFile.getParentFile();
        JSONArray repliesArr = root.optJSONArray("replies");
        if (repliesArr != null) {
            for (int i = 0; i < repliesArr.length(); i++) {
                JSONObject item = repliesArr.optJSONObject(i);
                if (item != null && item.optLong("rpid", -1) == targetRpid) {
                    return new Pair<>(meta, new Reply(true, item, true, cacheFolder));
                }
            }
        }
        return new Pair<>(meta, null);
    }

    /**
     * 清除指定视频目录下的评论缓存；若该目录下没有已缓存视频/音频，则一并清理目录。
     */
    public static void deleteReplyCache(File videoFolder) {
        if (videoFolder == null || !videoFolder.exists()) return;
        File jsonFile = getReplyCacheFile(videoFolder);
        if (jsonFile != null && jsonFile.exists()) jsonFile.delete();
        File tmpJson = new File(videoFolder, REPLY_CACHE_TMP_FILENAME);
        if (tmpJson.exists()) tmpJson.delete();
        File metaFile = new File(videoFolder, REPLY_META_FILENAME);
        if (metaFile.exists()) metaFile.delete();
        File imgDir = getReplyImageDir(videoFolder);
        if (imgDir != null && imgDir.exists()) FileUtil.deleteFolder(imgDir);
        File tmpImgDir = new File(videoFolder, REPLY_IMAGE_TMP_DIRNAME);
        if (tmpImgDir.exists()) FileUtil.deleteFolder(tmpImgDir);

        if (!hasMediaInFolder(videoFolder) && !new File(videoFolder, ".DOWNLOADING").exists()) {
            FileUtil.deleteFolder(videoFolder);
        }
    }

    public static String formatSize(long bytes) {
        if (bytes < 1024 * 1024) {
            return String.format(Locale.CHINA, "%.1fKB", bytes / 1024f);
        }
        return String.format(Locale.CHINA, "%.2fMB", bytes / 1000000f);
    }
}
