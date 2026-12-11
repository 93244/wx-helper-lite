package com.wxhelper.lite;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.media.MediaMetadataRetriever;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

final class SnsVideoForwarder {

    private static final int HEADER_COLOR = 0xFF9C5BB6;
    private static final int PARTIAL_ENCRYPT_LIMIT = 131072;

    private SnsVideoForwarder() {
    }

    private static final class DialogHolder {
        final Dialog dialog;
        final ProgressBar progressBar;
        final TextView statusView;
        final TextView percentView;

        DialogHolder(Dialog dialog, ProgressBar progressBar, TextView statusView, TextView percentView) {
            this.dialog = dialog;
            this.progressBar = progressBar;
            this.statusView = statusView;
            this.percentView = percentView;
        }
    }

    private static DialogHolder showProgressDialogBlocking(
            Activity activity,
            AtomicBoolean cancelled) {
        AtomicReference<DialogHolder> ref = new AtomicReference<>(null);
        CountDownLatch latch = new CountDownLatch(1);
        activity.runOnUiThread(() -> {
            try {
                if (cancelled.get() || activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                final float density = activity.getResources().getDisplayMetrics().density;
                final Dialog dialog = new Dialog(activity);
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
                dialog.setCancelable(false);

                LinearLayout root = new LinearLayout(activity);
                root.setOrientation(LinearLayout.VERTICAL);
                root.setBackgroundColor(Color.WHITE);

                LinearLayout header = new LinearLayout(activity);
                header.setOrientation(LinearLayout.HORIZONTAL);
                header.setBackgroundColor(HEADER_COLOR);
                header.setGravity(Gravity.CENTER_VERTICAL);
                int hPad = dp(density, 16);
                header.setPadding(hPad, 0, hPad, 0);

                TextView titleView = new TextView(activity);
                titleView.setText("转发给好友");
                titleView.setTextColor(Color.WHITE);
                titleView.setTextSize(17f);
                titleView.setTypeface(Typeface.DEFAULT_BOLD);
                header.addView(titleView, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                root.addView(header, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(density, 48)));

                LinearLayout body = new LinearLayout(activity);
                body.setOrientation(LinearLayout.VERTICAL);
                body.setGravity(Gravity.CENTER);
                int bodyPad = dp(density, 20);
                body.setPadding(bodyPad, dp(density, 24), bodyPad, dp(density, 16));

                ProgressBar progressBar = new ProgressBar(
                        activity, null, android.R.attr.progressBarStyleHorizontal);
                progressBar.setIndeterminate(false);
                progressBar.setMax(100);
                progressBar.setProgress(0);
                progressBar.setProgressTintList(ColorStateList.valueOf(HEADER_COLOR));
                body.addView(progressBar, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                TextView statusView = new TextView(activity);
                statusView.setText("正在获取视频...");
                statusView.setTextColor(0xFF333333);
                statusView.setTextSize(14f);
                statusView.setGravity(Gravity.CENTER);
                statusView.setPadding(0, dp(density, 12), 0, 0);
                body.addView(statusView, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                TextView percentView = new TextView(activity);
                percentView.setText("0%");
                percentView.setTextColor(0xFF888888);
                percentView.setTextSize(12f);
                percentView.setGravity(Gravity.CENTER);
                percentView.setPadding(0, dp(density, 4), 0, 0);
                body.addView(percentView, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                root.addView(body, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                LinearLayout footer = new LinearLayout(activity);
                footer.setOrientation(LinearLayout.HORIZONTAL);
                footer.setBackgroundColor(Color.WHITE);
                footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                footer.setPadding(dp(density, 12), 0, dp(density, 12), 0);

                TextView cancelBtn = new TextView(activity);
                cancelBtn.setText("取消");
                cancelBtn.setTextColor(0xFF444444);
                cancelBtn.setTextSize(14f);
                cancelBtn.setPadding(dp(density, 16), dp(density, 8), dp(density, 16), dp(density, 8));
                cancelBtn.setOnClickListener(v -> {
                    cancelled.set(true);
                    try {
                        dialog.dismiss();
                    } catch (Throwable ignored) {
                    }
                });
                footer.addView(cancelBtn);
                root.addView(footer, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(density, 44)));

                dialog.setOnDismissListener(d -> cancelled.set(true));
                dialog.setContentView(root);

                Window window = dialog.getWindow();
                if (window != null) {
                    window.setBackgroundDrawable(new ColorDrawable(Color.WHITE));
                    DisplayMetrics dm = activity.getResources().getDisplayMetrics();
                    WindowManager.LayoutParams lp = window.getAttributes();
                    lp.width = (int) (dm.widthPixels * 0.84f);
                    lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
                    window.setAttributes(lp);
                }

                dialog.show();
                ref.set(new DialogHolder(dialog, progressBar, statusView, percentView));
            } catch (Throwable ignored) {
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return ref.get();
    }

    static void forwardToFriend(Activity activity, LongScreenshotRenderer.VideoSource video) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || video == null) {
            return;
        }

        final AtomicBoolean cancelled = new AtomicBoolean(false);

        new Thread(() -> {
            File tmpRaw = null;
            File outMp4 = null;
            File outThumb = null;
            File readyMp4 = null;
            DialogHolder holder = null;
            String errorMsg = null;
            int resolvedDurationSec = video.durationSec > 0 ? video.durationSec : 1;

            try {
                File workDir = getWorkDir(activity);
                long ts = System.currentTimeMillis();
                outMp4 = new File(workDir, "sns_video_" + ts + ".mp4");
                outThumb = new File(workDir, "sns_video_thumb_" + ts + ".jpg");
                tmpRaw = new File(workDir, "sns_video_raw_" + ts + ".tmp");

                List<File> snsDirs = LongScreenshotRenderer.discoverSnsDirs(activity);
                boolean ready = false;

                // Fast Path (Tier 1): check local cached video from playing View or WeChat sns cache
                // WITHOUT showing any download progress dialog.
                List<File> localCandidates = new ArrayList<>(2);
                if (video.localVideoPath != null && !video.localVideoPath.isEmpty()) {
                    File direct = new File(video.localVideoPath);
                    if (direct.isFile() && direct.canRead() && direct.length() > 16384) {
                        localCandidates.add(direct);
                    }
                }
                if (video.mediaId != null && !video.mediaId.isEmpty() && !snsDirs.isEmpty()) {
                    File cached = findLocalVideoFile(snsDirs, video.mediaId);
                    if (cached != null && !localCandidates.contains(cached)) {
                        localCandidates.add(cached);
                    }
                }

                for (File cached : localCandidates) {
                    VideoMeta meta = validateAndExtractMeta(cached, outThumb);
                    if (meta != null) {
                        if (meta.durationSec > 0) {
                            resolvedDurationSec = meta.durationSec;
                        }
                        if (cached.getName().toLowerCase(Locale.US).endsWith(".mp4")) {
                            readyMp4 = cached;
                        } else {
                            copyFile(cached, outMp4, cancelled);
                            readyMp4 = outMp4;
                        }
                        ready = true;
                        break;
                    }
                }

                // Fallback Path (Tier 2): only show progress dialog if local cache missed and CDN download is needed.
                if (!ready && !cancelled.get()) {
                    if (video.url == null || video.url.isEmpty()) {
                        errorMsg = "未找到视频下载地址或本地缓存";
                    } else {
                        holder = showProgressDialogBlocking(activity, cancelled);
                        Dialog dialog = holder != null ? holder.dialog : null;
                        ProgressBar progressBar = holder != null ? holder.progressBar : null;
                        TextView statusView = holder != null ? holder.statusView : null;
                        TextView percentView = holder != null ? holder.percentView : null;

                        String[] failHolder = new String[1];
                        boolean[] encHolder = new boolean[1];
                        boolean downloaded = downloadFirstWorkingUrl(
                                activity, dialog, cancelled, progressBar, statusView, percentView,
                                video, tmpRaw, encHolder, failHolder);
                        if (!downloaded) {
                            errorMsg = failHolder[0] != null ? failHolder[0] : "视频下载失败";
                        } else if (!cancelled.get()) {
                            byte[] head = readHead(tmpRaw, 16);
                            boolean alreadyMp4 = isMp4Ftyp(head);
                            if (alreadyMp4 && !encHolder[0]) {
                                updateUi(activity, dialog, cancelled, progressBar, statusView, percentView,
                                        90, "正在校验视频文件...");
                                copyFile(tmpRaw, outMp4, cancelled);
                                VideoMeta meta = validateAndExtractMeta(outMp4, outThumb);
                                if (meta != null) {
                                    if (meta.durationSec > 0) {
                                        resolvedDurationSec = meta.durationSec;
                                    }
                                    readyMp4 = outMp4;
                                    ready = true;
                                }
                            }

                            if (!ready && !cancelled.get() && (!alreadyMp4 || encHolder[0])) {
                                VideoMeta decMeta = decryptVideoWithIsaac64(
                                        activity, dialog, cancelled, progressBar, statusView, percentView,
                                        tmpRaw, outMp4, outThumb, video.encKeyCandidates);
                                if (decMeta != null) {
                                    if (decMeta.durationSec > 0) {
                                        resolvedDurationSec = decMeta.durationSec;
                                    }
                                    readyMp4 = outMp4;
                                    ready = true;
                                } else if (alreadyMp4) {
                                    copyFile(tmpRaw, outMp4, cancelled);
                                    VideoMeta rawMeta = validateAndExtractMeta(outMp4, outThumb);
                                    if (rawMeta != null) {
                                        if (rawMeta.durationSec > 0) {
                                            resolvedDurationSec = rawMeta.durationSec;
                                        }
                                        readyMp4 = outMp4;
                                        ready = true;
                                    }
                                }
                                if (!ready && errorMsg == null) {
                                    errorMsg = video.encKeyCandidates.isEmpty()
                                            ? "视频流已加密但未提取到解密密钥"
                                            : "视频解密或格式校验失败";
                                }
                            }
                        }
                    }
                }

                if (ready && readyMp4 != null && !cancelled.get()) {
                    if (!outThumb.isFile() || outThumb.length() == 0) {
                        tryExtractThumbFallback(snsDirs, video, outThumb);
                    }
                    final DialogHolder finalHolder = holder;
                    if (finalHolder != null) {
                        updateUi(activity, finalHolder.dialog, cancelled,
                                finalHolder.progressBar, finalHolder.statusView, finalHolder.percentView,
                                100, "准备完成，正在打开转发界面...");
                    }
                    final File finalMp4 = readyMp4;
                    final File finalThumb = outThumb.isFile() && outThumb.length() > 0 ? outThumb : null;
                    final int finalDur = Math.max(1, resolvedDurationSec);
                    activity.runOnUiThread(() -> {
                        if (cancelled.get() || activity.isFinishing() || activity.isDestroyed()) {
                            return;
                        }
                        if (finalHolder != null && finalHolder.dialog != null) {
                            try {
                                finalHolder.dialog.dismiss();
                            } catch (Throwable ignored) {
                            }
                        }
                        launchForwardVideo(activity, finalMp4, finalThumb, finalDur);
                    });
                    return;
                }
            } catch (Throwable t) {
                errorMsg = t.getClass().getSimpleName() + ": " + t.getMessage();
            } finally {
                deleteQuietly(tmpRaw);
            }

            if (cancelled.get()) {
                deleteQuietly(outMp4);
                deleteQuietly(outThumb);
                return;
            }
            deleteQuietly(outMp4);
            deleteQuietly(outThumb);

            final DialogHolder errHolder = holder;
            final String finalErr = errorMsg != null && !errorMsg.isEmpty() ? errorMsg : "未知错误";
            activity.runOnUiThread(() -> {
                if (errHolder != null && errHolder.dialog != null) {
                    try {
                        if (errHolder.dialog.isShowing()) {
                            errHolder.dialog.dismiss();
                        }
                    } catch (Throwable ignored) {
                    }
                }
                if (!activity.isFinishing() && !activity.isDestroyed()) {
                    Toast.makeText(
                            activity,
                            "视频准备失败（请先在朋友圈播放加载视频后重试）：" + finalErr,
                            Toast.LENGTH_LONG
                    ).show();
                }
            });
        }, "wx-sns-video-forward").start();
    }

    private static File getWorkDir(Context context) {
        File baseDir = context.getExternalCacheDir();
        if (baseDir == null) {
            baseDir = context.getCacheDir();
        }
        File dir = new File(baseDir, "wx_long_shot");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        LongScreenshotRenderer.cleanOldCacheFiles(dir);
        return dir;
    }

    private static File findLocalVideoFile(List<File> snsDirs, String mediaId) {
        String md5 = LongScreenshotRenderer.md5Hex(mediaId);
        if (md5 == null || md5.length() < 2) {
            return null;
        }
        String d1 = md5.substring(0, 1);
        String d2 = md5.substring(1, 2);
        String[] prefixes = new String[] { "sight_", "sns_tmps_", "sightad_", "snsv_", "snstmp_" };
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
                        if (f.isFile() && f.length() > 1024 && f.canRead()) {
                            return f;
                        }
                    }
                }
            }
            File[] shardDirs = new File[] { shardDir, shardTwo };
            for (File dir : shardDirs) {
                if (!dir.isDirectory()) {
                    continue;
                }
                File[] files = dir.listFiles();
                if (files == null) {
                    continue;
                }
                for (File f : files) {
                    if (!f.isFile() || !f.canRead() || f.length() <= 16384) {
                        continue;
                    }
                    String fn = f.getName();
                    if (fn.startsWith("snst_") || fn.startsWith("snsb_")
                            || fn.startsWith("snsu_") || fn.startsWith("snsbl_")) {
                        continue;
                    }
                    if (fn.contains(mediaId) || fn.contains(md5)) {
                        return f;
                    }
                }
            }
        }
        return null;
    }

    private static boolean downloadFirstWorkingUrl(
            Activity activity,
            Dialog dialog,
            AtomicBoolean cancelled,
            ProgressBar progressBar,
            TextView statusView,
            TextView percentView,
            LongScreenshotRenderer.VideoSource video,
            File tmpRaw,
            boolean[] encOut,
            String[] errOut) {
        String rawUrl = video.url;
        String httpsUrl = rawUrl.startsWith("http://")
                ? ("https://" + rawUrl.substring("http://".length()))
                : rawUrl;

        Set<String> candidates = new LinkedHashSet<>();
        if (httpsUrl.contains("token=")) {
            candidates.add(httpsUrl);
            candidates.add(rawUrl);
        } else {
            List<String> idxList = new ArrayList<>();
            if (video.urlIdx != null && !video.urlIdx.isEmpty() && !"1".equals(video.urlIdx)) {
                idxList.add(video.urlIdx);
            }
            idxList.add("1");
            idxList.add("0");

            for (String token : video.tokenCandidates) {
                if (token == null || token.isEmpty()) {
                    continue;
                }
                String encodedToken = LongScreenshotRenderer.encodeParam(token);
                String sep = httpsUrl.contains("?") ? "&" : "?";
                for (String idxVal : idxList) {
                    if (!httpsUrl.contains("idx=")) {
                        candidates.add(httpsUrl + sep + "token=" + encodedToken + "&idx=" + idxVal);
                        candidates.add(httpsUrl + sep + "idx=" + idxVal + "&token=" + encodedToken);
                    } else {
                        candidates.add(httpsUrl + sep + "token=" + encodedToken);
                    }
                }
                candidates.add(httpsUrl + sep + "token=" + encodedToken);
            }
            candidates.add(httpsUrl);
            candidates.add(rawUrl);
        }

        for (String candidateUrl : candidates) {
            if (cancelled.get()) {
                return false;
            }
            updateUi(activity, dialog, cancelled, progressBar, statusView, percentView,
                    5, "正在下载朋友圈视频...");
            if (streamDownload(
                    activity, dialog, cancelled, progressBar, statusView, percentView,
                    candidateUrl, tmpRaw, encOut, errOut)) {
                return true;
            }
        }
        return false;
    }

    private static boolean streamDownload(
            Activity activity,
            Dialog dialog,
            AtomicBoolean cancelled,
            ProgressBar progressBar,
            TextView statusView,
            TextView percentView,
            String urlStr,
            File outFile,
            boolean[] encOut,
            String[] errOut) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "MicroMessenger Client");

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                errOut[0] = "HTTP " + code;
                return false;
            }
            encOut[0] = "1".equals(conn.getHeaderField("x-Enc"))
                    || "1".equals(conn.getHeaderField("X-Enc"));
            long totalLen = conn.getContentLengthLong();

            try (InputStream in = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(outFile)) {
                byte[] buf = new byte[32768];
                long readSum = 0L;
                int lastPct = 5;
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (cancelled.get()) {
                        return false;
                    }
                    fos.write(buf, 0, n);
                    readSum += n;
                    int pct;
                    if (totalLen > 0) {
                        pct = 5 + (int) Math.min(75, (readSum * 75L) / totalLen);
                    } else {
                        pct = Math.min(75, lastPct + 1);
                    }
                    if (pct > lastPct) {
                        lastPct = pct;
                        updateUi(activity, dialog, cancelled, progressBar, statusView, percentView,
                                pct, "正在下载视频 (" + (readSum / 1024) + " KB)...");
                    }
                }
                fos.flush();
            }
            return outFile.isFile() && outFile.length() > 1024;
        } catch (Throwable t) {
            errOut[0] = t.getClass().getSimpleName() + ": " + t.getMessage();
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static VideoMeta decryptVideoWithIsaac64(
            Activity activity,
            Dialog dialog,
            AtomicBoolean cancelled,
            ProgressBar progressBar,
            TextView statusView,
            TextView percentView,
            File tmpRaw,
            File outMp4,
            File outThumb,
            List<String> encKeys) {
        if (encKeys == null || encKeys.isEmpty() || !tmpRaw.isFile()) {
            return null;
        }
        byte[] head = readHead(tmpRaw, 16);
        if (head.length < 8) {
            return null;
        }
        boolean[][] combos = new boolean[][] {
                { true, true },
                { false, true },
                { true, false },
                { false, false }
        };
        byte[] probe = new byte[head.length];
        long fileLen = tmpRaw.length();

        for (String keyStr : encKeys) {
            if (cancelled.get()) {
                return null;
            }
            long seed = LongScreenshotRenderer.parseUnsignedLongSafe(keyStr);
            if (seed == 0L) {
                continue;
            }
            for (boolean[] combo : combos) {
                boolean reverseOrder = combo[0];
                boolean bigEndian = combo[1];
                LongScreenshotRenderer.Isaac64 probeCipher = new LongScreenshotRenderer.Isaac64(seed);
                probeCipher.xorPrefix(head, probe, head.length, reverseOrder, bigEndian);
                if (!isMp4Ftyp(probe)) {
                    continue;
                }

                // First try partial decryption (first 128 KB, standard WeChat video header encryption)
                updateUi(activity, dialog, cancelled, progressBar, statusView, percentView,
                        82, "正在解密视频...");
                long partialLimit = Math.min(fileLen, PARTIAL_ENCRYPT_LIMIT);
                if (streamDecryptFile(tmpRaw, outMp4, seed, reverseOrder, bigEndian, partialLimit,
                        cancelled, null)) {
                    VideoMeta meta = validateAndExtractMeta(outMp4, outThumb);
                    if (meta != null) {
                        return meta;
                    }
                }

                // Fallback: full-file streaming ISAAC-64 decryption
                if (fileLen > partialLimit && !cancelled.get()) {
                    if (streamDecryptFile(tmpRaw, outMp4, seed, reverseOrder, bigEndian, fileLen,
                            cancelled, (done, total) -> {
                                int pct = 82 + (int) Math.min(13, (done * 13L) / Math.max(1L, total));
                                updateUi(activity, dialog, cancelled, progressBar, statusView, percentView,
                                        pct, "正在完整解密视频...");
                            })) {
                        VideoMeta meta = validateAndExtractMeta(outMp4, outThumb);
                        if (meta != null) {
                            return meta;
                        }
                    }
                }
            }
        }
        return null;
    }

    private interface ChunkProgress {
        void onChunk(long done, long total);
    }

    private static boolean streamDecryptFile(
            File srcFile,
            File dstFile,
            long seed,
            boolean reverseOrder,
            boolean bigEndian,
            long encryptLimit,
            AtomicBoolean cancelled,
            ChunkProgress progress) {
        long totalLen = srcFile.length();
        LongScreenshotRenderer.Isaac64 cipher = new LongScreenshotRenderer.Isaac64(seed);
        cipher.reset(reverseOrder);
        try (FileInputStream fis = new FileInputStream(srcFile);
             FileOutputStream fos = new FileOutputStream(dstFile)) {
            byte[] inBuf = new byte[32768];
            byte[] outBuf = new byte[32768];
            long offset = 0L;
            int n;
            while ((n = fis.read(inBuf)) != -1) {
                if (cancelled.get()) {
                    return false;
                }
                if (offset < encryptLimit) {
                    int encBytes = (int) Math.min(n, encryptLimit - offset);
                    cipher.xorChunk(inBuf, 0, outBuf, 0, encBytes, reverseOrder, bigEndian);
                    if (encBytes < n) {
                        System.arraycopy(inBuf, encBytes, outBuf, encBytes, n - encBytes);
                    }
                    fos.write(outBuf, 0, n);
                } else {
                    fos.write(inBuf, 0, n);
                }
                offset += n;
                if (progress != null) {
                    progress.onChunk(offset, totalLen);
                }
            }
            fos.flush();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static final class VideoMeta {
        final int durationSec;

        VideoMeta(int durationSec) {
            this.durationSec = durationSec;
        }
    }

    private static VideoMeta validateAndExtractMeta(File mp4File, File thumbOut) {
        if (mp4File == null || !mp4File.isFile() || mp4File.length() <= 1024) {
            return null;
        }
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(mp4File.getAbsolutePath());
            String hasVideo = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO);
            if (!"yes".equalsIgnoreCase(hasVideo)) {
                return null;
            }
            String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            int durSec = 1;
            if (durStr != null && !durStr.isEmpty()) {
                try {
                    long ms = Long.parseLong(durStr.trim());
                    durSec = Math.max(1, (int) Math.round(ms / 1000.0));
                } catch (Throwable ignored) {
                }
            }
            if (thumbOut != null) {
                Bitmap frame = mmr.getFrameAtTime(0);
                if (frame == null) {
                    frame = mmr.getFrameAtTime(-1);
                }
                if (frame != null && !frame.isRecycled()) {
                    try (FileOutputStream fos = new FileOutputStream(thumbOut)) {
                        frame.compress(Bitmap.CompressFormat.JPEG, 88, fos);
                        fos.flush();
                    } catch (Throwable ignored) {
                    } finally {
                        frame.recycle();
                    }
                }
            }
            return new VideoMeta(durSec);
        } catch (Throwable ignored) {
            return null;
        } finally {
            try {
                mmr.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void tryExtractThumbFallback(
            List<File> snsDirs,
            LongScreenshotRenderer.VideoSource video,
            File outThumb) {
        if (video.mediaId != null && !video.mediaId.isEmpty() && snsDirs != null && !snsDirs.isEmpty()) {
            String md5 = LongScreenshotRenderer.md5Hex(video.mediaId);
            if (md5 != null && md5.length() >= 2) {
                String d1 = md5.substring(0, 1);
                String d2 = md5.substring(1, 2);
                String[] prefixes = new String[] { "snst_", "snsb_" };
                String[] idVariants = md5.equals(video.mediaId)
                        ? new String[] { video.mediaId }
                        : new String[] { video.mediaId, md5 };
                for (File snsDir : snsDirs) {
                    File[] dirs = new File[] {
                            new File(new File(snsDir, d1), d2),
                            new File(snsDir, d1 + d2),
                            snsDir
                    };
                    for (File dir : dirs) {
                        if (!dir.isDirectory()) continue;
                        for (String p : prefixes) {
                            for (String id : idVariants) {
                                File f = new File(dir, p + id);
                                if (f.isFile() && f.length() > 0 && f.canRead()) {
                                    try {
                                        copyFile(f, outThumb, new AtomicBoolean(false));
                                        return;
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private static void launchForwardVideo(Activity activity, File mp4File, File thumbFile, int durationSec) {
        Intent intent = new Intent();
        intent.setClassName(activity, "com.tencent.mm.ui.transmit.MsgRetransmitUI");
        intent.putExtra("Retr_File_Name", mp4File.getAbsolutePath());
        intent.putExtra("Retr_Msg_Type", 1);
        intent.putExtra("Retr_length", Math.max(1, durationSec));
        intent.putExtra("Retr_Video_IsExport", true);
        intent.putExtra("Retr_show_success_tips", true);
        if (thumbFile != null && thumbFile.isFile()) {
            intent.putExtra("image_path", thumbFile.getAbsolutePath());
        }
        activity.startActivity(intent);
    }

    private static boolean isMp4Ftyp(byte[] b) {
        return b != null && b.length >= 8
                && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p';
    }

    private static byte[] readHead(File file, int maxLen) {
        if (file == null || !file.isFile()) {
            return new byte[0];
        }
        int len = (int) Math.min(maxLen, file.length());
        byte[] buf = new byte[len];
        try (FileInputStream fis = new FileInputStream(file)) {
            int off = 0;
            while (off < len) {
                int n = fis.read(buf, off, len - off);
                if (n <= 0) break;
                off += n;
            }
            if (off == len) return buf;
            byte[] trimmed = new byte[off];
            System.arraycopy(buf, 0, trimmed, 0, off);
            return trimmed;
        } catch (Throwable ignored) {
            return new byte[0];
        }
    }

    private static void copyFile(File src, File dst, AtomicBoolean cancelled) throws IOException {
        try (FileInputStream fis = new FileInputStream(src);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = fis.read(buf)) != -1) {
                if (cancelled.get()) {
                    throw new IOException("Cancelled");
                }
                fos.write(buf, 0, n);
            }
            fos.flush();
        }
    }

    private static void updateUi(
            Activity activity,
            Dialog dialog,
            AtomicBoolean cancelled,
            ProgressBar progressBar,
            TextView statusView,
            TextView percentView,
            int pct,
            String text) {
        if (dialog == null || progressBar == null || statusView == null || percentView == null) {
            return;
        }
        activity.runOnUiThread(() -> {
            if (cancelled.get() || activity.isFinishing() || activity.isDestroyed() || !dialog.isShowing()) {
                return;
            }
            progressBar.setProgress(pct);
            statusView.setText(text);
            percentView.setText(pct + "%");
        });
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            file.delete();
        }
    }

    private static int dp(float density, int dp) {
        return Math.round(dp * density);
    }
}
