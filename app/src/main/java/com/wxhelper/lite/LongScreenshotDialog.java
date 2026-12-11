package com.wxhelper.lite;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

final class LongScreenshotDialog {

    private static final int HEADER_COLOR = 0xFF9C5BB6;
    private static final int MAX_TILE_HEIGHT = 3072;

    private LongScreenshotDialog() {
    }

    static void show(Activity activity, LongScreenshotRenderer.MomentData data) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || data == null) {
            return;
        }

        final float density = activity.getResources().getDisplayMetrics().density;
        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);

        // Purple top header bar with title + three-dot menu button
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setBackgroundColor(HEADER_COLOR);
        header.setGravity(Gravity.CENTER_VERTICAL);
        int hPad = dp(density, 16);
        header.setPadding(hPad, 0, dp(density, 8), 0);

        TextView titleView = new TextView(activity);
        titleView.setText("动态长截图");
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(18f);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(titleView, titleLp);

        TextView moreBtn = new TextView(activity);
        moreBtn.setText("⋮");
        moreBtn.setTextColor(Color.WHITE);
        moreBtn.setTextSize(24f);
        moreBtn.setGravity(Gravity.CENTER);
        int btnSize = dp(density, 44);
        header.addView(moreBtn, new LinearLayout.LayoutParams(btnSize, btnSize));

        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(density, 52)));

        // Middle scrollable preview area
        ScrollView scrollView = new ScrollView(activity);
        scrollView.setBackgroundColor(Color.WHITE);
        scrollView.setFillViewport(false);

        LinearLayout previewContainer = new LinearLayout(activity);
        previewContainer.setOrientation(LinearLayout.VERTICAL);
        previewContainer.setBackgroundColor(Color.WHITE);
        scrollView.addView(previewContainer, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout loadingBox = new LinearLayout(activity);
        loadingBox.setOrientation(LinearLayout.VERTICAL);
        loadingBox.setGravity(Gravity.CENTER);
        int loadPad = dp(density, 32);
        loadingBox.setPadding(loadPad, loadPad, loadPad, loadPad);

        ProgressBar progressBar = new ProgressBar(
                activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(false);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        progressBar.setProgressTintList(ColorStateList.valueOf(HEADER_COLOR));
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        int barMargin = dp(density, 24);
        pbLp.setMargins(barMargin, 0, barMargin, 0);
        loadingBox.addView(progressBar, pbLp);

        TextView loadingLabel = new TextView(activity);
        loadingLabel.setText("准备加载图片...");
        loadingLabel.setTextColor(0xFF444444);
        loadingLabel.setTextSize(14f);
        loadingLabel.setGravity(Gravity.CENTER);
        loadingLabel.setPadding(0, dp(density, 12), 0, 0);
        loadingBox.addView(loadingLabel);

        TextView percentLabel = new TextView(activity);
        percentLabel.setText("0%");
        percentLabel.setTextColor(0xFF888888);
        percentLabel.setTextSize(12f);
        percentLabel.setGravity(Gravity.CENTER);
        percentLabel.setPadding(0, dp(density, 4), 0, 0);
        loadingBox.addView(percentLabel);

        previewContainer.addView(loadingBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(scrollView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom white bar with left quality summary + right-aligned "返回" button
        LinearLayout footer = new LinearLayout(activity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setBackgroundColor(Color.WHITE);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(density, 16), 0, dp(density, 16), 0);

        TextView statusView = new TextView(activity);
        statusView.setText("");
        statusView.setTextColor(0xFF999999);
        statusView.setTextSize(11f);
        statusView.setSingleLine(true);
        footer.addView(statusView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView backBtn = new TextView(activity);
        backBtn.setText("返回");
        backBtn.setTextColor(0xFF222222);
        backBtn.setTextSize(15f);
        backBtn.setGravity(Gravity.CENTER);
        backBtn.setPadding(dp(density, 16), dp(density, 10), dp(density, 16), dp(density, 10));
        backBtn.setOnClickListener(v -> dialog.dismiss());
        footer.addView(backBtn);

        root.addView(footer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(density, 48)));

        dialog.setContentView(root);
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        final int dialogWidth = (int) (dm.widthPixels * 0.92f);
        final int maxDialogHeight = (int) (dm.heightPixels * 0.86f);
        final int chromeHeight = dp(density, 52 + 48);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.WHITE));
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.width = dialogWidth;
            lp.height = dp(density, 240);
            window.setAttributes(lp);
        }

        final Bitmap[] stitchedHolder = new Bitmap[1];
        final List<Bitmap> tileBitmaps = new ArrayList<>();
        final List<ImageView> tileViews = new ArrayList<>();
        final AtomicBoolean dismissed = new AtomicBoolean(false);

        moreBtn.setOnClickListener(v -> {
            PopupMenu popup = new PopupMenu(activity, moreBtn);
            popup.getMenu().add(0, 1, 0, "转发给好友");
            popup.getMenu().add(0, 2, 1, "转发到朋友圈");
            popup.getMenu().add(0, 3, 2, "分享");
            popup.setOnMenuItemClickListener(item -> {
                Bitmap ready = stitchedHolder[0];
                if (ready == null || ready.isRecycled()) {
                    Toast.makeText(activity, "图片尚未合成完成，请稍候", Toast.LENGTH_SHORT).show();
                    return true;
                }
                int id = item.getItemId();
                new Thread(() -> {
                    try {
                        if (id == 1) {
                            File file = LongScreenshotRenderer.saveToCacheJpeg(activity, ready);
                            activity.runOnUiThread(() -> {
                                if (!activity.isFinishing()) {
                                    LongScreenshotRenderer.launchForwardToFriend(activity, file);
                                }
                            });
                        } else if (id == 2) {
                            File file = LongScreenshotRenderer.saveToCacheJpeg(activity, ready);
                            activity.runOnUiThread(() -> {
                                if (!activity.isFinishing()) {
                                    LongScreenshotRenderer.launchForwardToMoments(activity, file);
                                }
                            });
                        } else if (id == 3) {
                            Uri uri = LongScreenshotRenderer.saveToMediaStore(activity, ready);
                            activity.runOnUiThread(() -> {
                                if (!activity.isFinishing()) {
                                    if (uri != null) {
                                        LongScreenshotRenderer.launchShareSystem(activity, uri);
                                    } else {
                                        Toast.makeText(activity, "保存图片失败，无法分享", Toast.LENGTH_SHORT).show();
                                    }
                                }
                            });
                        }
                    } catch (Throwable t) {
                        activity.runOnUiThread(() -> Toast.makeText(
                                activity,
                                "操作失败: " + t.getMessage(),
                                Toast.LENGTH_SHORT
                        ).show());
                    }
                }, "wx-long-shot-export").start();
                return true;
            });
            popup.show();
        });

        dialog.setOnDismissListener(d -> {
            dismissed.set(true);
            for (ImageView iv : tileViews) {
                iv.setImageDrawable(null);
            }
            tileViews.clear();
            for (Bitmap tile : tileBitmaps) {
                if (tile != null && !tile.isRecycled() && tile != stitchedHolder[0]) {
                    tile.recycle();
                }
            }
            tileBitmaps.clear();
            if (stitchedHolder[0] != null && !stitchedHolder[0].isRecycled()) {
                stitchedHolder[0].recycle();
                stitchedHolder[0] = null;
            }
        });

        dialog.show();

        new Thread(() -> {
            LongScreenshotRenderer.RenderResult result = null;
            LongScreenshotRenderer.ProgressListener progressListener = (completed, total, stageText) -> {
                int pct = total > 0
                        ? Math.max(0, Math.min(100, Math.round(completed * 100f / total)))
                        : 0;
                activity.runOnUiThread(() -> {
                    if (dismissed.get() || activity.isFinishing()
                            || activity.isDestroyed() || !dialog.isShowing()) {
                        return;
                    }
                    progressBar.setProgress(pct);
                    if (stageText != null && !stageText.isEmpty()) {
                        loadingLabel.setText(stageText);
                    }
                    percentLabel.setText(pct + "%");
                });
            };
            try {
                result = LongScreenshotRenderer.renderWithDiagnostic(activity, data, progressListener);
            } catch (Throwable t) {
                result = new LongScreenshotRenderer.RenderResult(
                        null, "合成异常: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            final LongScreenshotRenderer.RenderResult finalResult = result;
            final Bitmap finalBitmap = finalResult != null ? finalResult.bitmap : null;
            final String diagnostic = finalResult != null ? finalResult.diagnostic : "";
            activity.runOnUiThread(() -> {
                if (dismissed.get() || activity.isFinishing() || activity.isDestroyed() || !dialog.isShowing()) {
                    if (finalBitmap != null && !finalBitmap.isRecycled()) {
                        finalBitmap.recycle();
                    }
                    return;
                }
                previewContainer.removeAllViews();
                if (finalBitmap == null) {
                    if (window != null) {
                        WindowManager.LayoutParams lp = window.getAttributes();
                        lp.width = dialogWidth;
                        lp.height = Math.min(maxDialogHeight, dp(density, 320));
                        window.setAttributes(lp);
                    }
                    TextView errView = new TextView(activity);
                    String errMsg = "未能加载朋友圈图片，请先点开原图或检查网络后重试";
                    if (diagnostic != null && !diagnostic.isEmpty()) {
                        errMsg += "\n\n" + diagnostic;
                    }
                    errView.setText(errMsg);
                    errView.setTextColor(0xFF666666);
                    errView.setTextSize(14f);
                    errView.setGravity(Gravity.CENTER);
                    int pad = dp(density, 24);
                    errView.setPadding(pad, pad, pad, pad);
                    previewContainer.addView(errView, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    return;
                }

                int fullHits = finalResult.fullResHits;
                int loaded = finalResult.loadedCount;
                if (fullHits >= loaded && loaded > 0) {
                    statusView.setText("原图 " + fullHits + "/" + loaded);
                } else if (fullHits > 0) {
                    statusView.setText("原图 " + fullHits + "/" + loaded + " (点此看详情)");
                } else {
                    statusView.setText("缩略/界面图 " + loaded + "张 (点此看详情)");
                }
                if (diagnostic != null && !diagnostic.isEmpty()) {
                    statusView.setOnClickListener(v -> Toast.makeText(
                            activity, diagnostic, Toast.LENGTH_LONG).show());
                }

                stitchedHolder[0] = finalBitmap;
                int totalH = finalBitmap.getHeight();
                int width = finalBitmap.getWidth();
                if (width > 0 && window != null) {
                    int scaledImgH = Math.round(totalH * (dialogWidth / (float) width));
                    int desiredH = Math.min(maxDialogHeight, scaledImgH + chromeHeight);
                    WindowManager.LayoutParams lp = window.getAttributes();
                    lp.width = dialogWidth;
                    lp.height = Math.max(dp(density, 180), desiredH);
                    window.setAttributes(lp);
                }
                if (totalH <= MAX_TILE_HEIGHT) {
                    ImageView iv = createTileImageView(activity, finalBitmap);
                    tileViews.add(iv);
                    previewContainer.addView(iv, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                } else {
                    int tileCount = (totalH + MAX_TILE_HEIGHT - 1) / MAX_TILE_HEIGHT;
                    int baseH = totalH / tileCount;
                    int y = 0;
                    for (int i = 0; i < tileCount; i++) {
                        int tileH = (i == tileCount - 1) ? (totalH - y) : baseH;
                        Bitmap tile = Bitmap.createBitmap(finalBitmap, 0, y, width, tileH);
                        tileBitmaps.add(tile);
                        ImageView iv = createTileImageView(activity, tile);
                        tileViews.add(iv);
                        previewContainer.addView(iv, new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                        y += tileH;
                    }
                }
            });
        }, "wx-long-shot-render").start();
    }

    private static ImageView createTileImageView(Activity activity, Bitmap bitmap) {
        ImageView iv = new ImageView(activity);
        iv.setAdjustViewBounds(true);
        iv.setScaleType(ImageView.ScaleType.FIT_XY);
        iv.setImageBitmap(bitmap);
        return iv;
    }

    private static int dp(float density, int dp) {
        return Math.round(dp * density);
    }
}
