package com.wxhelper.lite;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class LongScreenshotRenderer {

    private static final int DEFAULT_WIDTH = 1080;
    private static final int MAX_CANVAS_HEIGHT = 16000;
    private static final int HORIZONTAL_MARGIN = 24;
    private static final int TOP_PADDING = 28;
    private static final int BOTTOM_PADDING = 28;
    private static final int IMAGE_SPACING = 6;
    private static final int TEXT_BOTTOM_GAP = 24;
    private static final int TIMESTAMP_TOP_GAP = 20;

    private static volatile boolean wxamResolved = false;
    private static volatile Method wxamToPicBufMethod;
    private static volatile Method wxamToGifMethod;
    private static volatile Method wxamToPicPathMethod;
    private static volatile String lastRenderSummary = "暂无";

    static final class ImageSource {
        final String url;
        final String thumbUrl;
        final String mediaId;
        final List<String> tokenCandidates;
        final String urlIdx;
        final List<String> encKeyCandidates;
        volatile Bitmap fallbackBitmap;
        volatile boolean ownsFallbackBitmap;

        ImageSource(String url, String thumbUrl, String mediaId, Bitmap fallbackBitmap) {
            this(url, thumbUrl, mediaId, null, null, null, fallbackBitmap, false);
        }

        ImageSource(
                String url,
                String thumbUrl,
                String mediaId,
                Bitmap fallbackBitmap,
                boolean ownsFallbackBitmap) {
            this(url, thumbUrl, mediaId, null, null, null, fallbackBitmap, ownsFallbackBitmap);
        }

        ImageSource(
                String url,
                String thumbUrl,
                String mediaId,
                List<String> tokenCandidates,
                String urlIdx,
                Bitmap fallbackBitmap,
                boolean ownsFallbackBitmap) {
            this(url, thumbUrl, mediaId, tokenCandidates, urlIdx, null, fallbackBitmap, ownsFallbackBitmap);
        }

        ImageSource(
                String url,
                String thumbUrl,
                String mediaId,
                List<String> tokenCandidates,
                String urlIdx,
                List<String> encKeyCandidates,
                Bitmap fallbackBitmap,
                boolean ownsFallbackBitmap) {
            this.url = url;
            this.thumbUrl = thumbUrl;
            this.mediaId = mediaId;
            this.tokenCandidates = tokenCandidates != null
                    ? Collections.unmodifiableList(new ArrayList<>(tokenCandidates))
                    : Collections.emptyList();
            this.urlIdx = urlIdx;
            this.encKeyCandidates = encKeyCandidates != null
                    ? Collections.unmodifiableList(new ArrayList<>(encKeyCandidates))
                    : Collections.emptyList();
            this.fallbackBitmap = fallbackBitmap;
            this.ownsFallbackBitmap = ownsFallbackBitmap;
        }
    }

    static final class VideoSource {
        final String url;
        final String thumbUrl;
        final String mediaId;
        final List<String> tokenCandidates;
        final String urlIdx;
        final List<String> encKeyCandidates;
        final int durationSec;
        final String localVideoPath;

        VideoSource(
                String url,
                String thumbUrl,
                String mediaId,
                List<String> tokenCandidates,
                String urlIdx,
                List<String> encKeyCandidates,
                int durationSec) {
            this(url, thumbUrl, mediaId, tokenCandidates, urlIdx, encKeyCandidates, durationSec, null);
        }

        VideoSource(
                String url,
                String thumbUrl,
                String mediaId,
                List<String> tokenCandidates,
                String urlIdx,
                List<String> encKeyCandidates,
                int durationSec,
                String localVideoPath) {
            this.url = url;
            this.thumbUrl = thumbUrl;
            this.mediaId = mediaId;
            this.tokenCandidates = tokenCandidates != null
                    ? Collections.unmodifiableList(new ArrayList<>(tokenCandidates))
                    : Collections.emptyList();
            this.urlIdx = urlIdx;
            this.encKeyCandidates = encKeyCandidates != null
                    ? Collections.unmodifiableList(new ArrayList<>(encKeyCandidates))
                    : Collections.emptyList();
            this.durationSec = durationSec;
            this.localVideoPath = localVideoPath;
        }

        VideoSource withLocalPath(String path) {
            if (path == null || path.isEmpty()) {
                return this;
            }
            return new VideoSource(
                    url, thumbUrl, mediaId, tokenCandidates, urlIdx, encKeyCandidates, durationSec, path);
        }
    }

    static final class MomentData {
        final String localId;
        final String snsId;
        final String text;
        final long createTimeSec;
        final List<ImageSource> images;
        final boolean nonPhotoPost;
        final VideoSource video;

        MomentData(
                String localId,
                String snsId,
                String text,
                long createTimeSec,
                List<ImageSource> images) {
            this(localId, snsId, text, createTimeSec, images, false, null);
        }

        MomentData(
                String localId,
                String snsId,
                String text,
                long createTimeSec,
                List<ImageSource> images,
                boolean nonPhotoPost) {
            this(localId, snsId, text, createTimeSec, images, nonPhotoPost, null);
        }

        MomentData(
                String localId,
                String snsId,
                String text,
                long createTimeSec,
                List<ImageSource> images,
                boolean nonPhotoPost,
                VideoSource video) {
            this.localId = localId != null ? localId : "";
            this.snsId = snsId != null ? snsId : "";
            this.text = text != null ? text.trim() : "";
            this.createTimeSec = createTimeSec;
            this.images = images != null
                    ? Collections.unmodifiableList(new ArrayList<>(images))
                    : Collections.emptyList();
            this.nonPhotoPost = nonPhotoPost;
            this.video = video;
        }

        boolean hasImages() {
            return !images.isEmpty();
        }

        boolean hasVideo() {
            return video != null && ((video.url != null && !video.url.isEmpty())
                    || (video.mediaId != null && !video.mediaId.isEmpty()));
        }

        MomentData snapshotFallbackBitmaps() {
            List<ImageSource> snapped = new ArrayList<>(images.size());
            for (ImageSource src : images) {
                Bitmap copy = null;
                boolean ownedCopy = false;
                Bitmap orig = src.fallbackBitmap;
                if (orig != null && !orig.isRecycled()) {
                    try {
                        copy = orig.copy(Bitmap.Config.ARGB_8888, false);
                        ownedCopy = copy != null;
                    } catch (Throwable ignored) {
                    }
                }
                if (src.ownsFallbackBitmap && orig != null && orig != copy && !orig.isRecycled()) {
                    orig.recycle();
                    src.fallbackBitmap = null;
                    src.ownsFallbackBitmap = false;
                }
                snapped.add(new ImageSource(
                        src.url, src.thumbUrl, src.mediaId, src.tokenCandidates,
                        src.urlIdx, src.encKeyCandidates, copy, ownedCopy));
            }
            return new MomentData(localId, snsId, text, createTimeSec, snapped, nonPhotoPost, video);
        }
    }

    interface ProgressListener {
        void onProgress(int completed, int total, String stageText);
    }

    static final class RenderResult {
        final Bitmap bitmap;
        final String diagnostic;
        final int fullResHits;
        final int loadedCount;

        RenderResult(Bitmap bitmap, String diagnostic) {
            this(bitmap, diagnostic, 0, 0);
        }

        RenderResult(Bitmap bitmap, String diagnostic, int fullResHits, int loadedCount) {
            this.bitmap = bitmap;
            this.diagnostic = diagnostic;
            this.fullResHits = fullResHits;
            this.loadedCount = loadedCount;
        }
    }

    private static final class RenderStats {
        int totalImages;
        int snsDirCount;
        int localFullHits;
        int netFullHits;
        int localThumbHits;
        int netThumbHits;
        int uiFallbackHits;
        int wxgfDecoded;
        int isaacDecrypted;
        boolean sawXEnc;
        final List<String> missNotes = new ArrayList<>();
        String firstSampleInfo = "";
        String lastFailure = "";

        String format() {
            StringBuilder sb = new StringBuilder();
            sb.append("共").append(totalImages).append("张图，本地原图=").append(localFullHits)
                    .append("，网络原图=").append(netFullHits)
                    .append("，本地缩略=").append(localThumbHits)
                    .append("，网络缩略=").append(netThumbHits)
                    .append("，界面图=").append(uiFallbackHits)
                    .append("，sns目录=").append(snsDirCount);
            if (wxgfDecoded > 0) {
                sb.append("，WXGF解码=").append(wxgfDecoded);
            }
            if (isaacDecrypted > 0) {
                sb.append("，ISAAC解密=").append(isaacDecrypted);
            }
            if (sawXEnc) {
                sb.append("，x-Enc=1");
            }
            if (!missNotes.isEmpty()) {
                sb.append("\n未取原图：");
                for (int i = 0; i < missNotes.size(); i++) {
                    if (i > 0) sb.append("; ");
                    sb.append(missNotes.get(i));
                }
            }
            if (lastFailure != null && !lastFailure.isEmpty()) {
                sb.append("\n详情：").append(lastFailure);
            }
            if (firstSampleInfo != null && !firstSampleInfo.isEmpty()) {
                sb.append("\n样本：").append(firstSampleInfo);
            }
            return sb.toString();
        }
    }

    private LongScreenshotRenderer() {
    }

    static String getLastRenderSummary() {
        return lastRenderSummary;
    }

    static Bitmap render(Context context, MomentData data) {
        return renderWithDiagnostic(context, data, null).bitmap;
    }

    static RenderResult renderWithDiagnostic(Context context, MomentData data) {
        return renderWithDiagnostic(context, data, null);
    }

    static RenderResult renderWithDiagnostic(
            Context context,
            MomentData data,
            ProgressListener listener) {
        RenderStats stats = new RenderStats();
        if (data == null || !data.hasImages()) {
            lastRenderSummary = "未检测到图片数据";
            return new RenderResult(null, lastRenderSummary);
        }

        int totalImages = data.images.size();
        int totalSteps = totalImages + 1;
        notifyProgress(listener, 0, totalSteps, "准备加载图片 (0/" + totalImages + ")...");

        stats.totalImages = totalImages;
        List<File> snsDirs = discoverSnsDirs(context);
        stats.snsDirCount = snsDirs.size();
        ImageSource first = data.images.get(0);
        stats.firstSampleInfo = summarizeSource(first);
        List<Bitmap> decoded = new ArrayList<>();
        List<Boolean> owned = new ArrayList<>();
        try {
            for (int i = 0; i < totalImages; i++) {
                ImageSource src = data.images.get(i);
                notifyProgress(listener, i, totalSteps,
                        "正在加载原图 (" + (i + 1) + "/" + totalImages + ")...");
                int fullBefore = stats.localFullHits + stats.netFullHits;
                Bitmap bmp = loadImage(context, src, snsDirs, stats);
                int fullAfter = stats.localFullHits + stats.netFullHits;
                if (fullAfter == fullBefore && stats.missNotes.size() < 3) {
                    stats.missNotes.add("#" + (i + 1)
                            + "(tok=" + src.tokenCandidates.size()
                            + ",key=" + src.encKeyCandidates.size()
                            + ",fail=" + stats.lastFailure + ")");
                }
                if (bmp != null && !bmp.isRecycled()) {
                    decoded.add(bmp);
                    owned.add(bmp != src.fallbackBitmap || src.ownsFallbackBitmap);
                }
                notifyProgress(listener, i + 1, totalSteps,
                        "已加载图片 (" + (i + 1) + "/" + totalImages + ")");
            }
            if (decoded.isEmpty()) {
                String summary = stats.format();
                lastRenderSummary = summary;
                return new RenderResult(null, summary);
            }

            notifyProgress(listener, totalImages, totalSteps, "正在拼接长截图...");

            int[] candidateWidths = new int[] { DEFAULT_WIDTH, 864, 720 };
            int chosenWidth = 720;
            StaticLayout chosenLayout = null;
            int chosenHeight = 0;

            String timeStr = formatTime(data.createTimeSec);
            for (int w : candidateWidths) {
                int contentWidth = w - HORIZONTAL_MARGIN * 2;
                float scaleFactor = w / (float) DEFAULT_WIDTH;

                StaticLayout layout = buildTextLayout(data.text, contentWidth, scaleFactor);
                int h = Math.round(TOP_PADDING * scaleFactor);
                if (layout != null) {
                    h += layout.getHeight() + Math.round(TEXT_BOTTOM_GAP * scaleFactor);
                }
                int spacing = Math.max(2, Math.round(IMAGE_SPACING * scaleFactor));
                for (int i = 0; i < decoded.size(); i++) {
                    Bitmap b = decoded.get(i);
                    int scaledH = Math.max(1, Math.round(b.getHeight() * (contentWidth / (float) b.getWidth())));
                    h += scaledH;
                    if (i + 1 < decoded.size()) {
                        h += spacing;
                    }
                }
                if (!timeStr.isEmpty()) {
                    TextPaint measureTimePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                    measureTimePaint.setTextSize(32f * scaleFactor);
                    Paint.FontMetrics tfm = measureTimePaint.getFontMetrics();
                    int timeHeight = (int) Math.ceil(tfm.bottom - tfm.top) + 4;
                    h += Math.round(TIMESTAMP_TOP_GAP * scaleFactor) + timeHeight;
                }
                h += Math.round(BOTTOM_PADDING * scaleFactor);

                chosenWidth = w;
                chosenLayout = layout;
                chosenHeight = h;
                if (h <= MAX_CANVAS_HEIGHT) {
                    break;
                }
            }

            if (chosenHeight > MAX_CANVAS_HEIGHT) {
                chosenHeight = MAX_CANVAS_HEIGHT;
            }

            Bitmap canvasBmp = Bitmap.createBitmap(chosenWidth, Math.max(1, chosenHeight), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(canvasBmp);
            canvas.drawColor(Color.WHITE);

            float scaleFactor = chosenWidth / (float) DEFAULT_WIDTH;
            int contentWidth = chosenWidth - HORIZONTAL_MARGIN * 2;
            int y = Math.round(TOP_PADDING * scaleFactor);

            if (chosenLayout != null) {
                canvas.save();
                canvas.translate(HORIZONTAL_MARGIN, y);
                chosenLayout.draw(canvas);
                canvas.restore();
                y += chosenLayout.getHeight() + Math.round(TEXT_BOTTOM_GAP * scaleFactor);
            }

            Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            int spacing = Math.max(2, Math.round(IMAGE_SPACING * scaleFactor));
            for (int i = 0; i < decoded.size(); i++) {
                Bitmap b = decoded.get(i);
                int scaledH = Math.max(1, Math.round(b.getHeight() * (contentWidth / (float) b.getWidth())));
                Rect dst = new Rect(HORIZONTAL_MARGIN, y, HORIZONTAL_MARGIN + contentWidth, y + scaledH);
                canvas.drawBitmap(b, null, dst, bmpPaint);
                y += scaledH + spacing;
            }

            if (!timeStr.isEmpty()) {
                y += Math.round((TIMESTAMP_TOP_GAP - IMAGE_SPACING) * scaleFactor);
                TextPaint timePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                timePaint.setColor(0xFF666666);
                timePaint.setTextSize(32f * scaleFactor);
                Paint.FontMetrics fm = timePaint.getFontMetrics();
                canvas.drawText(timeStr, HORIZONTAL_MARGIN, y - fm.ascent, timePaint);
            }

            String summary = stats.format();
            lastRenderSummary = summary;
            notifyProgress(listener, totalSteps, totalSteps, "合成完成");
            return new RenderResult(canvasBmp, summary, stats.localFullHits + stats.netFullHits, decoded.size());
        } finally {
            for (int i = 0; i < decoded.size(); i++) {
                if (owned.get(i)) {
                    Bitmap b = decoded.get(i);
                    if (b != null && !b.isRecycled()) {
                        b.recycle();
                    }
                }
            }
            for (ImageSource src : data.images) {
                if (src.ownsFallbackBitmap && src.fallbackBitmap != null && !src.fallbackBitmap.isRecycled()) {
                    src.fallbackBitmap.recycle();
                    src.fallbackBitmap = null;
                }
            }
        }
    }

    private static void notifyProgress(
            ProgressListener listener,
            int completed,
            int total,
            String stageText) {
        if (listener != null) {
            try {
                listener.onProgress(completed, total, stageText);
            } catch (Throwable ignored) {
            }
        }
    }

    private static StaticLayout buildTextLayout(String text, int width, float scaleFactor) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xFF222222);
        paint.setTextSize(42f * scaleFactor);
        return StaticLayout.Builder.obtain(text, 0, text.length(), paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(6f * scaleFactor, 1.15f)
                .setIncludePad(true)
                .build();
    }

    private static String formatTime(long createTimeSec) {
        if (createTimeSec <= 0) {
            return "";
        }
        long ms = createTimeSec < 10_000_000_000L ? createTimeSec * 1000L : createTimeSec;
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(new Date(ms));
    }

    private static Bitmap loadImage(
            Context context,
            ImageSource src,
            List<File> snsDirs,
            RenderStats stats) {
        if (src == null) {
            return null;
        }

        // Tier 1: Local WeChat SNS full-res cache (snsb_ / snsu_)
        if (src.mediaId != null && !src.mediaId.isEmpty() && !snsDirs.isEmpty()) {
            Bitmap localFull = loadFromLocalSnsCache(
                    context, snsDirs, src.mediaId,
                    new String[] { "snsb_", "snsu_" }, stats);
            if (localFull != null) {
                if (Math.max(localFull.getWidth(), localFull.getHeight()) >= 400) {
                    stats.localFullHits++;
                    return localFull;
                }
                if (!localFull.isRecycled()) {
                    localFull.recycle();
                }
            }
        }

        // Tier 2: CDN HTTP/HTTPS full-res download
        if (src.url != null && !src.url.isEmpty() && !isVideoUrl(src.url)) {
            Bitmap netFull = downloadAndDecode(context, src, false, stats);
            if (netFull != null) {
                stats.netFullHits++;
                return netFull;
            }
        }

        // Tier 3a: Local WeChat SNS thumbnail cache (snst_)
        if (src.mediaId != null && !src.mediaId.isEmpty() && !snsDirs.isEmpty()) {
            Bitmap localThumb = loadFromLocalSnsCache(
                    context, snsDirs, src.mediaId,
                    new String[] { "snst_" }, stats);
            if (localThumb != null) {
                stats.localThumbHits++;
                return localThumb;
            }
        }

        // Tier 3b: CDN HTTP/HTTPS thumbnail download
        if (src.thumbUrl != null && !src.thumbUrl.isEmpty()
                && !src.thumbUrl.equals(src.url) && !isVideoUrl(src.thumbUrl)) {
            Bitmap netThumb = downloadAndDecode(context, src, true, stats);
            if (netThumb != null) {
                stats.netThumbHits++;
                return netThumb;
            }
        }

        // Tier 4: On-screen extracted Bitmap fallback
        if (src.fallbackBitmap != null && !src.fallbackBitmap.isRecycled()) {
            stats.uiFallbackHits++;
            return src.fallbackBitmap;
        }

        return null;
    }

    static List<File> discoverSnsDirs(Context context) {
        Set<File> microMsgRoots = new LinkedHashSet<>();
        if (context != null) {
            File filesDir = context.getFilesDir();
            if (filesDir != null && filesDir.getParentFile() != null) {
                microMsgRoots.add(new File(filesDir.getParentFile(), "MicroMsg"));
                microMsgRoots.add(new File(filesDir, "MicroMsg"));
            }
            File extFiles = context.getExternalFilesDir(null);
            if (extFiles != null && extFiles.getParentFile() != null) {
                microMsgRoots.add(new File(extFiles.getParentFile(), "MicroMsg"));
            }
            File extCache = context.getExternalCacheDir();
            if (extCache != null && extCache.getParentFile() != null) {
                microMsgRoots.add(new File(extCache.getParentFile(), "MicroMsg"));
            }
        }
        try {
            File sd = Environment.getExternalStorageDirectory();
            if (sd != null) {
                microMsgRoots.add(new File(sd, "Android/data/com.tencent.mm/MicroMsg"));
                microMsgRoots.add(new File(sd, "tencent/MicroMsg"));
            }
        } catch (Throwable ignored) {
        }

        List<File> snsDirs = new ArrayList<>();
        for (File root : microMsgRoots) {
            if (!root.isDirectory() || !root.canRead()) {
                continue;
            }
            File[] children = root.listFiles();
            if (children == null) {
                continue;
            }
            for (File child : children) {
                if (!child.isDirectory()) {
                    continue;
                }
                String name = child.getName();
                if (name.length() == 32 && isHexString(name)) {
                    File sns = new File(child, "sns");
                    if (sns.isDirectory() && sns.canRead()) {
                        snsDirs.add(sns);
                    }
                }
            }
        }
        return snsDirs;
    }

    private static boolean isHexString(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    private static Bitmap loadFromLocalSnsCache(
            Context context,
            List<File> snsDirs,
            String mediaId,
            String[] prefixes,
            RenderStats stats) {
        String md5 = md5Hex(mediaId);
        if (md5 == null || md5.length() < 2) {
            return null;
        }
        String d1 = md5.substring(0, 1);
        String d2 = md5.substring(1, 2);
        String[] idVariants = md5.equals(mediaId)
                ? new String[] { mediaId }
                : new String[] { mediaId, md5 };

        for (File snsDir : snsDirs) {
            File shardDir = new File(new File(snsDir, d1), d2);
            File shardTwo = new File(snsDir, d1 + d2);
            File[] searchDirs = new File[] { shardDir, shardTwo, snsDir };
            for (File dir : searchDirs) {
                if (!dir.isDirectory()) {
                    continue;
                }
                for (String prefix : prefixes) {
                    for (String id : idVariants) {
                        File f = new File(dir, prefix + id);
                        if (f.isFile() && f.length() > 0 && f.canRead()) {
                            byte[] bytes = readFileBytes(f);
                            if (bytes != null) {
                                Bitmap bmp = decodeImageBytes(context, bytes, stats);
                                if (bmp != null) {
                                    return bmp;
                                }
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    static String md5Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (byte b : digest) {
                int v = b & 0xff;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] readFileBytes(File file) {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(file.length(), 4 * 1024 * 1024))) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class FetchResult {
        final byte[] bytes;
        final boolean encryptedHeader;

        FetchResult(byte[] bytes, boolean encryptedHeader) {
            this.bytes = bytes;
            this.encryptedHeader = encryptedHeader;
        }
    }

    private static Bitmap downloadAndDecode(
            Context context,
            ImageSource src,
            boolean useThumb,
            RenderStats stats) {
        String rawUrl = useThumb ? src.thumbUrl : src.url;
        if (rawUrl == null || rawUrl.isEmpty() || isVideoUrl(rawUrl)) {
            return null;
        }

        String httpsUrl = rawUrl.startsWith("http://")
                ? ("https://" + rawUrl.substring("http://".length()))
                : rawUrl;

        List<String> baseUrls = new ArrayList<>(2);
        if (!useThumb && rawUrl.contains("qpic.cn")) {
            String upgraded = upgradeThumbPathToFull(httpsUrl);
            if (upgraded != null && !upgraded.equals(httpsUrl)) {
                baseUrls.add(upgraded);
            }
        }
        baseUrls.add(httpsUrl);

        List<String> idxList = new ArrayList<>();
        if (src.urlIdx != null && !src.urlIdx.isEmpty() && !"1".equals(src.urlIdx)) {
            idxList.add(src.urlIdx);
        }
        idxList.add("1");
        idxList.add("0");

        Set<String> candidates = new LinkedHashSet<>();
        for (String base : baseUrls) {
            if (base.contains("token=")) {
                candidates.add(base);
                continue;
            }
            for (String token : src.tokenCandidates) {
                if (token == null || token.isEmpty()) {
                    continue;
                }
                String encodedToken = encodeParam(token);
                String sep = base.contains("?") ? "&" : "?";
                for (String idxVal : idxList) {
                    if (!base.contains("idx=")) {
                        candidates.add(base + sep + "token=" + encodedToken + "&idx=" + idxVal);
                        candidates.add(base + sep + "idx=" + idxVal + "&token=" + encodedToken);
                    } else {
                        candidates.add(base + sep + "token=" + encodedToken);
                    }
                }
                candidates.add(base + sep + "token=" + encodedToken);
            }
        }
        candidates.add(httpsUrl);
        candidates.add(rawUrl);

        for (String candidateUrl : candidates) {
            FetchResult res = fetchBytes(candidateUrl, stats);
            if (res == null || res.bytes == null || res.bytes.length == 0) {
                continue;
            }
            boolean rawMagic = hasKnownImageMagic(res.bytes);
            if (!res.encryptedHeader || rawMagic) {
                Bitmap bmp = decodeImageBytes(context, res.bytes, stats);
                if (bmp != null) {
                    return bmp;
                }
            }
            if (!src.encKeyCandidates.isEmpty()) {
                Bitmap dec = tryIsaac64DecryptAndDecode(context, res.bytes, src.encKeyCandidates, stats);
                if (dec != null) {
                    return dec;
                }
            }
            if (res.encryptedHeader && !rawMagic) {
                Bitmap bmp = decodeImageBytes(context, res.bytes, stats);
                if (bmp != null) {
                    return bmp;
                }
            }
        }
        return null;
    }

    static String encodeParam(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (Throwable ignored) {
            return value;
        }
    }

    private static String summarizeSource(ImageSource src) {
        if (src == null) {
            return "";
        }
        String host = "";
        if (src.url != null && !src.url.isEmpty()) {
            try {
                URL u = new URL(src.url);
                host = u.getHost();
            } catch (Throwable ignored) {
            }
        }
        boolean hasId = src.mediaId != null && !src.mediaId.isEmpty();
        return "id=" + (hasId ? "有" : "无")
                + ", tokens=" + src.tokenCandidates.size()
                + ", keys=" + src.encKeyCandidates.size()
                + (host.isEmpty() ? "" : ", host=" + host);
    }

    static boolean isVideoUrl(String url) {
        if (url == null) {
            return false;
        }
        String lower = url.toLowerCase(Locale.US);
        if (lower.contains("wxsnsdythumb")) {
            return false;
        }
        return lower.contains(".mp4")
                || lower.contains("vweixin")
                || lower.contains("wxsnsdy")
                || lower.contains("snsdyvideo")
                || lower.contains("snsvideo")
                || lower.contains("shsnsvideo")
                || lower.contains("videodownload")
                || lower.contains("finder.video")
                || lower.contains("wxvideo");
    }

    private static String upgradeThumbPathToFull(String url) {
        if (url == null) {
            return null;
        }
        if (url.endsWith("/150")) {
            return url.substring(0, url.length() - 4) + "/0";
        }
        int qIdx = url.indexOf("/150?");
        if (qIdx >= 0) {
            return url.substring(0, qIdx) + "/0" + url.substring(qIdx + 4);
        }
        return null;
    }

    private static FetchResult fetchBytes(String urlStr, RenderStats stats) {
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(urlStr);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(10000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("Accept", "image/jpeg,image/png,image/webp,*/*");
                conn.setRequestProperty("User-Agent", "MicroMessenger Client");

                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    stats.lastFailure = "HTTP " + code;
                    return null;
                }
                boolean encrypted = "1".equals(conn.getHeaderField("x-Enc"))
                        || "1".equals(conn.getHeaderField("X-Enc"));
                if (encrypted) {
                    stats.sawXEnc = true;
                }
                try (InputStream in = conn.getInputStream();
                     ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                    }
                    return new FetchResult(out.toByteArray(), encrypted);
                }
            } catch (IOException ioe) {
                stats.lastFailure = ioe.getClass().getSimpleName() + ": " + ioe.getMessage();
                if (attempt == 1) {
                    return null;
                }
            } catch (Throwable t) {
                stats.lastFailure = t.getClass().getSimpleName() + ": " + t.getMessage();
                return null;
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return null;
    }

    private static boolean hasKnownImageMagic(byte[] b) {
        if (b == null || b.length < 4) {
            return false;
        }
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        int b2 = b[2] & 0xFF;
        int b3 = b[3] & 0xFF;
        // JPEG: FF D8 FF
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true;
        // PNG: 89 50 4E 47
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true;
        // WEBP: RIFF
        if (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46) return true;
        // GIF: GIF8
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return true;
        // WXGF: wxgf
        if (b0 == 0x77 && b1 == 0x78 && b2 == 0x67 && b3 == 0x66) return true;
        // HEIF/HEIC/AVIF: ....ftyp
        return b.length >= 12
                && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p';
    }

    private static Bitmap tryIsaac64DecryptAndDecode(
            Context context,
            byte[] encrypted,
            List<String> keyCandidates,
            RenderStats stats) {
        if (encrypted == null || encrypted.length < 8 || keyCandidates == null) {
            return null;
        }
        boolean[][] combos = new boolean[][] {
                { true, true },
                { false, true },
                { true, false },
                { false, false }
        };
        int probeLen = Math.min(16, encrypted.length);
        byte[] probe = new byte[probeLen];

        for (String keyStr : keyCandidates) {
            long seed = parseUnsignedLongSafe(keyStr);
            if (seed == 0L) {
                continue;
            }
            for (boolean[] combo : combos) {
                boolean reverseOrder = combo[0];
                boolean bigEndian = combo[1];
                Isaac64 cipher = new Isaac64(seed);
                cipher.xorPrefix(encrypted, probe, probeLen, reverseOrder, bigEndian);
                if (!hasKnownImageMagic(probe)) {
                    continue;
                }

                // WeChat Moments images encrypt the ENTIRE file with ISAAC-64; decrypt full buffer first.
                byte[] copyAll = new byte[encrypted.length];
                Isaac64 allCipher = new Isaac64(seed);
                allCipher.xorPrefix(encrypted, copyAll, encrypted.length, reverseOrder, bigEndian);
                Bitmap bmpAll = decodeImageBytes(context, copyAll, stats);
                if (bmpAll != null) {
                    stats.isaacDecrypted++;
                    return bmpAll;
                }

                // Fallback only if whole-file decryption did not decode (e.g. partial 128KB encryption).
                int firstLimit = Math.min(encrypted.length, 131072);
                if (encrypted.length > firstLimit) {
                    byte[] copy = encrypted.clone();
                    Isaac64 prefixCipher = new Isaac64(seed);
                    prefixCipher.xorPrefix(encrypted, copy, firstLimit, reverseOrder, bigEndian);
                    Bitmap bmpPrefix = decodeImageBytes(context, copy, stats);
                    if (bmpPrefix != null) {
                        stats.isaacDecrypted++;
                        return bmpPrefix;
                    }
                }
            }
        }
        return null;
    }

    static long parseUnsignedLongSafe(String s) {
        if (s == null) {
            return 0L;
        }
        String trimmed = s.trim();
        if (trimmed.isEmpty() || "0".equals(trimmed)) {
            return 0L;
        }
        try {
            return Long.parseUnsignedLong(trimmed);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    static final class Isaac64 {
        private static final int RANDSIZ = 256;
        private static final long GOLDEN_RATIO = 0x9e3779b97f4a7c13L;

        private final long[] randrsl = new long[RANDSIZ];
        private final long[] mm = new long[RANDSIZ];
        private long aa;
        private long bb;
        private long cc;
        private int randcnt;
        private long curWord;
        private int curWordByte = 8;

        Isaac64(long seed) {
            randrsl[0] = seed;
            randinit(true);
        }

        private void randinit(boolean flag) {
            long a = GOLDEN_RATIO;
            long b = GOLDEN_RATIO;
            long c = GOLDEN_RATIO;
            long d = GOLDEN_RATIO;
            long e = GOLDEN_RATIO;
            long f = GOLDEN_RATIO;
            long g = GOLDEN_RATIO;
            long h = GOLDEN_RATIO;
            aa = 0L;
            bb = 0L;
            cc = 0L;

            for (int i = 0; i < 4; i++) {
                a -= e; f ^= h >>> 9;  h += a;
                b -= f; g ^= a << 9;   a += b;
                c -= g; h ^= b >>> 23; b += c;
                d -= h; a ^= c << 15;  c += d;
                e -= a; b ^= d >>> 14; d += e;
                f -= b; c ^= e << 20;  e += f;
                g -= c; d ^= f >>> 17; f += g;
                h -= d; e ^= g << 14;  g += h;
            }

            for (int i = 0; i < RANDSIZ; i += 8) {
                if (flag) {
                    a += randrsl[i];     b += randrsl[i + 1];
                    c += randrsl[i + 2]; d += randrsl[i + 3];
                    e += randrsl[i + 4]; f += randrsl[i + 5];
                    g += randrsl[i + 6]; h += randrsl[i + 7];
                }
                a -= e; f ^= h >>> 9;  h += a;
                b -= f; g ^= a << 9;   a += b;
                c -= g; h ^= b >>> 23; b += c;
                d -= h; a ^= c << 15;  c += d;
                e -= a; b ^= d >>> 14; d += e;
                f -= b; c ^= e << 20;  e += f;
                g -= c; d ^= f >>> 17; f += g;
                h -= d; e ^= g << 14;  g += h;
                mm[i] = a;     mm[i + 1] = b; mm[i + 2] = c; mm[i + 3] = d;
                mm[i + 4] = e; mm[i + 5] = f; mm[i + 6] = g; mm[i + 7] = h;
            }

            if (flag) {
                for (int i = 0; i < RANDSIZ; i += 8) {
                    a += mm[i];     b += mm[i + 1];
                    c += mm[i + 2]; d += mm[i + 3];
                    e += mm[i + 4]; f += mm[i + 5];
                    g += mm[i + 6]; h += mm[i + 7];
                    a -= e; f ^= h >>> 9;  h += a;
                    b -= f; g ^= a << 9;   a += b;
                    c -= g; h ^= b >>> 23; b += c;
                    d -= h; a ^= c << 15;  c += d;
                    e -= a; b ^= d >>> 14; d += e;
                    f -= b; c ^= e << 20;  e += f;
                    g -= c; d ^= f >>> 17; f += g;
                    h -= d; e ^= g << 14;  g += h;
                    mm[i] = a;     mm[i + 1] = b; mm[i + 2] = c; mm[i + 3] = d;
                    mm[i + 4] = e; mm[i + 5] = f; mm[i + 6] = g; mm[i + 7] = h;
                }
            }

            isaac64();
            randcnt = RANDSIZ;
        }

        private void isaac64() {
            cc++;
            bb += cc;
            for (int i = 0; i < RANDSIZ; i++) {
                long x = mm[i];
                switch (i & 3) {
                    case 0:
                        aa = ~(aa ^ (aa << 21));
                        break;
                    case 1:
                        aa = aa ^ (aa >>> 5);
                        break;
                    case 2:
                        aa = aa ^ (aa << 12);
                        break;
                    default:
                        aa = aa ^ (aa >>> 33);
                        break;
                }
                aa += mm[(i + 128) & 255];
                long y = mm[(int) ((x >>> 3) & 255)] + aa + bb;
                mm[i] = y;
                bb = mm[(int) ((y >>> 11) & 255)] + x;
                randrsl[i] = bb;
            }
        }

        private long nextWord(boolean reverseOrder) {
            if (reverseOrder) {
                if (randcnt-- <= 0) {
                    isaac64();
                    randcnt = RANDSIZ - 1;
                }
                return randrsl[randcnt];
            } else {
                if (randcnt >= RANDSIZ) {
                    isaac64();
                    randcnt = 0;
                }
                return randrsl[randcnt++];
            }
        }

        void reset(boolean reverseOrder) {
            randcnt = reverseOrder ? RANDSIZ : 0;
            curWord = 0L;
            curWordByte = 8;
        }

        void xorChunk(
                byte[] src,
                int srcOff,
                byte[] dst,
                int dstOff,
                int len,
                boolean reverseOrder,
                boolean bigEndian) {
            for (int i = 0; i < len; i++) {
                if (curWordByte >= 8) {
                    curWord = nextWord(reverseOrder);
                    curWordByte = 0;
                }
                byte keyByte = bigEndian
                        ? (byte) (curWord >>> (56 - (curWordByte * 8)))
                        : (byte) (curWord >>> (curWordByte * 8));
                dst[dstOff + i] = (byte) (src[srcOff + i] ^ keyByte);
                curWordByte++;
            }
        }

        void xorPrefix(byte[] src, byte[] dst, int len, boolean reverseOrder, boolean bigEndian) {
            reset(reverseOrder);
            xorChunk(src, 0, dst, 0, len, reverseOrder, bigEndian);
        }
    }

    private static Bitmap decodeImageBytes(Context context, byte[] bytes, RenderStats stats) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        Bitmap standard = decodeSampled(bytes, 1440);
        if (standard != null) {
            return standard;
        }

        // Try WeChat's MMWXGFJNI decoder (handles WXGF / WXAM encoded images)
        byte[] decodedBytes = tryDecodeWxgf(context, bytes);
        if (decodedBytes != null && decodedBytes.length > 0) {
            Bitmap wxgfBmp = decodeSampled(decodedBytes, 1440);
            if (wxgfBmp != null) {
                stats.wxgfDecoded++;
                return wxgfBmp;
            }
        }

        if (isWxgfHeader(bytes)) {
            stats.lastFailure = "WXGF格式解码失败";
        } else if (stats.lastFailure.isEmpty()) {
            stats.lastFailure = "图片解码失败(" + bytes.length + "B)";
        }
        return null;
    }

    private static boolean isWxgfHeader(byte[] bytes) {
        return bytes.length >= 4
                && bytes[0] == 'w' && bytes[1] == 'x' && bytes[2] == 'g' && bytes[3] == 'f';
    }

    private static byte[] tryDecodeWxgf(Context context, byte[] bytes) {
        if (context == null) {
            return null;
        }
        ensureWxgfMethods(context.getClassLoader());
        Method[] candidates = new Method[] { wxamToPicBufMethod, wxamToGifMethod };
        for (Method m : candidates) {
            if (m != null) {
                try {
                    Object res = m.invoke(null, (Object) bytes);
                    if (res instanceof byte[] && ((byte[]) res).length > 0) {
                        return (byte[]) res;
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        if (wxamToPicPathMethod != null) {
            File tmpIn = null;
            File tmpOut = null;
            try {
                File dir = context.getCacheDir();
                tmpIn = File.createTempFile("wxam_in_", ".tmp", dir);
                tmpOut = File.createTempFile("wxam_out_", ".jpg", dir);
                try (FileOutputStream fos = new FileOutputStream(tmpIn)) {
                    fos.write(bytes);
                }
                wxamToPicPathMethod.invoke(null, tmpIn.getAbsolutePath(), tmpOut.getAbsolutePath());
                if (tmpOut.isFile() && tmpOut.length() > 0) {
                    return readFileBytes(tmpOut);
                }
            } catch (Throwable ignored) {
            } finally {
                if (tmpIn != null) tmpIn.delete();
                if (tmpOut != null) tmpOut.delete();
            }
        }
        return null;
    }

    private static synchronized void ensureWxgfMethods(ClassLoader cl) {
        if (wxamResolved || cl == null) {
            return;
        }
        wxamResolved = true;
        try {
            Class<?> jniCls = Class.forName("com.tencent.mm.plugin.gif.MMWXGFJNI", true, cl);
            for (Method m : jniCls.getDeclaredMethods()) {
                Class<?>[] params = m.getParameterTypes();
                Class<?> ret = m.getReturnType();
                String name = m.getName();
                if (params.length == 1 && params[0] == byte[].class && ret == byte[].class) {
                    m.setAccessible(true);
                    if (name.contains("PicBuf") || name.contains("2Pic")) {
                        wxamToPicBufMethod = m;
                    } else if (name.contains("Gif") || wxamToGifMethod == null) {
                        wxamToGifMethod = m;
                    }
                } else if (params.length == 2 && params[0] == String.class && params[1] == String.class
                        && name.contains("Wxam2Pic")) {
                    m.setAccessible(true);
                    wxamToPicPathMethod = m;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Bitmap decodeSampled(byte[] bytes, int maxWidth) {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            if (opts.outWidth <= 0 || opts.outHeight <= 0) {
                return null;
            }
            int inSample = 1;
            while (opts.outWidth / inSample > maxWidth * 2) {
                inSample *= 2;
            }
            BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
            decodeOpts.inSampleSize = inSample;
            decodeOpts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, decodeOpts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static File saveToCacheJpeg(Context context, Bitmap bitmap) throws Exception {
        if (context == null || bitmap == null || bitmap.isRecycled()) {
            return null;
        }
        File baseDir = context.getExternalCacheDir();
        if (baseDir == null) {
            baseDir = context.getCacheDir();
        }
        File dir = new File(baseDir, "wx_long_shot");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("Cannot create cache dir: " + dir.getAbsolutePath());
        }
        cleanOldCacheFiles(dir);
        File outFile = new File(dir, "sns_long_" + System.currentTimeMillis() + ".jpg");
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, fos)) {
                throw new IllegalStateException("Bitmap compress failed");
            }
            fos.flush();
        }
        return outFile;
    }

    static void cleanOldCacheFiles(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) {
            return;
        }
        long cutoff = System.currentTimeMillis() - 2L * 60L * 60L * 1000L;
        for (File f : files) {
            if (f != null && f.isFile() && f.lastModified() > 0L && f.lastModified() < cutoff) {
                try {
                    f.delete();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    static Uri saveToMediaStore(Context context, Bitmap bitmap) throws Exception {
        if (context == null || bitmap == null || bitmap.isRecycled()) {
            return null;
        }
        String fileName = "wx_long_shot_" + System.currentTimeMillis() + ".jpg";
        ContentResolver resolver = context.getContentResolver();

        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/WeChatLongShot");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);

            Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri != null) {
                try (OutputStream os = resolver.openOutputStream(uri)) {
                    if (os == null || !bitmap.compress(Bitmap.CompressFormat.JPEG, 92, os)) {
                        throw new IllegalStateException("Failed to write MediaStore image");
                    }
                    os.flush();
                } catch (Exception e) {
                    resolver.delete(uri, null, null);
                    throw e;
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                resolver.update(uri, done, null, null);
                return uri;
            }
        }

        File picDir = new File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "WeChatLongShot");
        if (!picDir.exists() && !picDir.mkdirs()) {
            picDir = context.getExternalCacheDir();
        }
        File outFile = new File(picDir, fileName);
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, fos);
            fos.flush();
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DATA, outFile.getAbsolutePath());
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            String inserted = MediaStore.Images.Media.insertImage(
                    resolver, outFile.getAbsolutePath(), fileName, "WeChat Long Screenshot");
            if (inserted != null) {
                uri = Uri.parse(inserted);
            }
        }
        return uri;
    }

    static void forwardToFriend(Activity activity, Bitmap bitmap) throws Exception {
        File file = saveToCacheJpeg(activity, bitmap);
        launchForwardToFriend(activity, file);
    }

    static void launchForwardToFriend(Activity activity, File file) {
        if (activity == null || file == null) {
            return;
        }
        Intent intent = new Intent();
        intent.setClassName(activity, "com.tencent.mm.ui.transmit.MsgRetransmitUI");
        intent.putExtra("Retr_File_Name", file.getAbsolutePath());
        intent.putExtra("Retr_Msg_Type", 0);
        intent.putExtra("Retr_Compress_Type", 1);
        intent.putExtra("Retr_show_success_tips", true);
        activity.startActivity(intent);
    }

    static void forwardToMoments(Activity activity, Bitmap bitmap) throws Exception {
        File file = saveToCacheJpeg(activity, bitmap);
        launchForwardToMoments(activity, file);
    }

    static void launchForwardToMoments(Activity activity, File file) {
        if (activity == null || file == null) {
            return;
        }
        ArrayList<String> paths = new ArrayList<>();
        paths.add(file.getAbsolutePath());

        Intent intent = new Intent();
        intent.setClassName(activity, "com.tencent.mm.plugin.sns.ui.SnsUploadUI");
        intent.putExtra("Ksnsupload_type", 0);
        intent.putStringArrayListExtra("sns_kemdia_path_list", paths);
        intent.putExtra("sns_kemdia_path", file.getAbsolutePath());
        intent.putExtra("KSnsPostManu", true);
        intent.putExtra("KTouchCameraTime", System.currentTimeMillis() / 1000L);
        activity.startActivity(intent);
    }

    static void shareSystem(Activity activity, Bitmap bitmap) throws Exception {
        Uri uri = saveToMediaStore(activity, bitmap);
        launchShareSystem(activity, uri);
    }

    static void launchShareSystem(Activity activity, Uri uri) {
        if (activity == null || uri == null) {
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("image/jpeg");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent chooser = Intent.createChooser(send, "分享动态长截图");
        chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        activity.startActivity(chooser);
    }
}
