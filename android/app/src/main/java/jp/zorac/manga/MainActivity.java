package jp.zorac.manga;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.content.res.ColorStateList;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 漫画ビューアー
 * ZIP/CBZ・PDF・画像（複数選択／フォルダ）対応。
 * 提供：ヨキワークス https://joki-works.com
 */
public class MainActivity extends Activity {
    private static final int REQ_OPEN_FILES = 1;
    // デザイントークン: 墨の暗色バー、生成りの文字、朱のアクセント1色
    private static final int COLOR_BAR = Color.argb(242, 22, 19, 15);
    private static final int COLOR_PAPER = Color.rgb(247, 241, 225);
    private static final int COLOR_MUTED = Color.rgb(207, 199, 184);
    private static final int COLOR_ACCENT = Color.rgb(164, 74, 63);
    private static final int COLOR_STROKE = Color.rgb(90, 85, 76);
    private static final int COLOR_INK = Color.rgb(46, 42, 36);
    private static final int REQ_OPEN_FOLDER = 2;
    private static final int REQ_SHELF = 3;

    private MangaView mangaView;
    private TextView clockView;
    private TextView titleView;
    private LinearLayout emptyView;
    private TextView pageLabel;
    private LinearLayout topBar;
    private LinearLayout bottomBar;
    private Button spreadButton;
    private Button directionButton;
    private SeekBar seekBar;
    private boolean menuVisible = true;
    private boolean seeking = false;

    private PageSource source;
    private int page = 0;
    private int displayedCount = 1;
    private boolean rtl = true;          // true: 右から左（日本の漫画）
    private int spreadMode = 0;          // 0:自動(横画面) 1:常に見開き 2:常に1ページ
    private String bookTitle = "";
    private String bookType = "";
    private String currentUri = "";
    private boolean importing = false;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private int loadGeneration = 0;
    private final ArrayDeque<Integer> pageHistory = new ArrayDeque<>();
    private AlertDialog progressDialog;

    private final Runnable clockTick = new Runnable() {
        @Override public void run() {
            clockView.setText(new SimpleDateFormat("HH:mm", Locale.JAPAN).format(new Date()));
            main.postDelayed(this, 10000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        SharedPreferences prefs = getSharedPreferences("manga", MODE_PRIVATE);
        rtl = prefs.getBoolean("rtl", true);
        spreadMode = prefs.getInt("spreadMode", 0);
        page = prefs.getInt("page", 0);
        bookTitle = prefs.getString("title", "");
        bookType = prefs.getString("type", "");
        currentUri = prefs.getString("uri", "");

        buildUi();
        hideSystemBars();
        main.post(clockTick);

        if (!handleIntent(getIntent())) {
            restoreCurrentBook();
        }
        updateChrome();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(clockTick);
        closeSource();
        io.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        // Android 10以前でも落ちない旧方式（縦書きビューアーで確認済み）
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable roundedBg(int fill, int strokeColor, float radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(radiusDp));
        bg.setColor(fill);
        if (strokeColor != 0) bg.setStroke(dp(1), strokeColor);
        return bg;
    }

    private Button makeButton(String text, View.OnClickListener listener) {
        return makeButton(text, listener, false);
    }

    private Button makeButton(String text, View.OnClickListener listener, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(primary ? Color.WHITE : COLOR_PAPER);
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT, primary ? Typeface.BOLD : Typeface.NORMAL);
        b.setAllCaps(false);
        b.setBackground(primary
                ? roundedBg(COLOR_ACCENT, 0, 999)
                : roundedBg(Color.argb(40, 247, 241, 225), COLOR_STROKE, 999));
        b.setPadding(dp(16), dp(8), dp(16), dp(8));
        b.setMinHeight(dp(48));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        b.setLayoutParams(lp);
        b.setOnClickListener(listener);
        return b;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        mangaView = new MangaView(this);
        mangaView.setListener(new MangaView.Listener() {
            @Override public void onTapZone(int zone) {
                // zone: -1=左, 0=中央, 1=右
                if (zone == 0) {
                    toggleMenu();
                } else if (source != null) {
                    boolean next = rtl ? (zone < 0) : (zone > 0);
                    if (next) nextPage(); else prevPage();
                } else {
                    toggleMenu();
                }
            }
            @Override public void onSwipeNext() { if (source != null) nextPage(); }
            @Override public void onSwipePrev() { if (source != null) prevPage(); }
        });
        root.addView(mangaView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        emptyView = new LinearLayout(this);
        emptyView.setOrientation(LinearLayout.VERTICAL);
        emptyView.setGravity(Gravity.CENTER_HORIZONTAL);
        emptyView.setBackground(roundedBg(COLOR_PAPER, 0, 24));
        emptyView.setPadding(dp(28), dp(22), dp(28), dp(22));

        TextView emptyTitle = new TextView(this);
        emptyTitle.setText("漫画ビューアー");
        emptyTitle.setTextColor(COLOR_INK);
        emptyTitle.setTextSize(26);
        emptyTitle.setTypeface(Typeface.SERIF, Typeface.BOLD);
        emptyTitle.setGravity(Gravity.CENTER);
        emptyView.addView(emptyTitle);

        View accentRule = new View(this);
        accentRule.setBackgroundColor(COLOR_ACCENT);
        LinearLayout.LayoutParams ruleLp = new LinearLayout.LayoutParams(dp(48), dp(3));
        ruleLp.setMargins(0, dp(12), 0, dp(16));
        accentRule.setLayoutParams(ruleLp);
        emptyView.addView(accentRule);

        TextView emptyBody = new TextView(this);
        emptyBody.setText("「開く」から ZIP/CBZ・PDF・画像を選んでください。\n画像は複数選択、フォルダごとでも開けます。\n\n左タップで次へ／右タップで前へ（右→左）\n真ん中タップでメニュー、ピンチで拡大\n音量キーでもページ送りできます。");
        emptyBody.setTextColor(COLOR_INK);
        emptyBody.setTextSize(15);
        emptyBody.setLineSpacing(0f, 1.5f);
        emptyBody.setGravity(Gravity.CENTER);
        emptyView.addView(emptyBody);

        LinearLayout emptyButtons = new LinearLayout(this);
        emptyButtons.setOrientation(LinearLayout.HORIZONTAL);
        emptyButtons.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams emptyButtonsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        emptyButtonsLp.setMargins(0, dp(16), 0, 0);
        emptyButtons.setLayoutParams(emptyButtonsLp);
        emptyButtons.addView(makeButton("開く", v -> openFiles(), true));
        emptyButtons.addView(makeButton("フォルダ", v -> openFolder()));
        emptyButtons.addView(makeButton("履歴", v -> showHistory()));
        emptyButtons.addView(makeButton("本棚", v -> showShelf()));
        // 紙カードの上では輪郭ボタンの文字色を墨に寄せる
        for (int i = 1; i < emptyButtons.getChildCount(); i++) {
            ((Button) emptyButtons.getChildAt(i)).setTextColor(COLOR_INK);
        }
        emptyView.addView(emptyButtons);

        int emptyWidth = Math.min(dp(560),
                getResources().getDisplayMetrics().widthPixels - dp(40));
        FrameLayout.LayoutParams emptyLp = new FrameLayout.LayoutParams(
                emptyWidth, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        emptyLp.setMargins(dp(20), dp(20), dp(20), dp(20));
        root.addView(emptyView, emptyLp);

        // 左上の時計（縦書きビューアーと同じ）
        clockView = new TextView(this);
        clockView.setTextColor(COLOR_PAPER);
        clockView.setTextSize(13);
        clockView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        clockView.setBackground(roundedBg(Color.argb(160, 22, 19, 15), COLOR_STROKE, 999));
        clockView.setPadding(dp(10), dp(3), dp(10), dp(3));
        FrameLayout.LayoutParams clockLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        clockLp.setMargins(dp(10), dp(10), 0, 0);
        root.addView(clockView, clockLp);

        // 上部メニュー
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.VERTICAL);
        topBar.setBackgroundColor(COLOR_BAR);
        topBar.setPadding(dp(12), dp(10), dp(12), dp(8));

        titleView = new TextView(this);
        titleView.setTextColor(COLOR_PAPER);
        titleView.setTextSize(16);
        titleView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleView.setPadding(dp(58), dp(2), 0, dp(6)); // 時計と重ならないように
        topBar.addView(titleView);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER_VERTICAL);
        buttons.addView(makeButton("開く", v -> openFiles(), true));
        buttons.addView(makeButton("フォルダ", v -> openFolder()));
        buttons.addView(makeButton("履歴", v -> showHistory()));
        buttons.addView(makeButton("本棚", v -> showShelf()));
        spreadButton = makeButton("", v -> {
            spreadMode = (spreadMode + 1) % 3;
            savePrefs();
            updateChrome();
            showPageExact(page);
        });
        buttons.addView(spreadButton);
        directionButton = makeButton("", v -> {
            rtl = !rtl;
            savePrefs();
            updateChrome();
            showPageExact(page);
        });
        buttons.addView(directionButton);
        buttons.addView(makeButton("提供", v -> showAbout()));
        HorizontalScrollView buttonScroll = new HorizontalScrollView(this);
        buttonScroll.setHorizontalScrollBarEnabled(false);
        buttonScroll.addView(buttons);
        topBar.addView(buttonScroll);

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP);
        root.addView(topBar, topLp);

        // 下部メニュー（ページスライダー）
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);
        bottomBar.setBackgroundColor(COLOR_BAR);
        bottomBar.setPadding(dp(14), dp(8), dp(14), dp(12));

        pageLabel = new TextView(this);
        pageLabel.setTextColor(COLOR_PAPER);
        pageLabel.setTextSize(14);
        pageLabel.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        pageLabel.setMinWidth(dp(76));
        bottomBar.addView(pageLabel);

        // 見開きの組み合わせがずれたとき、1ページだけ送って合わせ直す
        bottomBar.addView(makeButton("1ページ送る", v -> shiftOnePage()));

        seekBar = new SeekBar(this);
        seekBar.setProgressTintList(ColorStateList.valueOf(COLOR_ACCENT));
        seekBar.setThumbTintList(ColorStateList.valueOf(COLOR_ACCENT));
        seekBar.setProgressBackgroundTintList(ColorStateList.valueOf(COLOR_STROKE));
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && source != null) {
                    updatePageLabel(progress);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { seeking = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                seeking = false;
                if (source != null && sb.getProgress() != page) {
                    pageHistory.push(page);
                    showPage(sb.getProgress());
                }
            }
        });
        bottomBar.addView(seekBar, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        FrameLayout.LayoutParams bottomLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        root.addView(bottomBar, bottomLp);
        root.bringChildToFront(clockView); // メニューの上でも時計を読めるように

        setContentView(root);
        mangaView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> {
            if ((orr - ol) == 0 && (r - l) > 0 && source != null) {
                showPageExact(page);
            }
        });
    }

    private void showAbout() {
        new AlertDialog.Builder(this)
                .setTitle("漫画ビューアー")
                .setMessage("ZIP/CBZ・PDF・画像対応の漫画ビューアーです。\n\n提供：ヨキワークス\njoki-works.com")
                .setPositiveButton("サイトを開く", (d, w) -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://joki-works.com")));
                    } catch (Exception ignored) { }
                })
                .setNegativeButton("閉じる", null)
                .show();
    }

    private void toggleMenu() {
        menuVisible = !menuVisible;
        updateChrome();
        if (menuVisible) {
            topBar.setAlpha(0f);
            bottomBar.setAlpha(0f);
            topBar.animate().alpha(1f).setDuration(180).start();
            bottomBar.animate().alpha(1f).setDuration(180).start();
        }
    }

    private void updateChrome() {
        boolean barsVisible = menuVisible && source != null;
        topBar.setVisibility(barsVisible ? View.VISIBLE : View.GONE);
        bottomBar.setVisibility(barsVisible ? View.VISIBLE : View.GONE);
        emptyView.setVisibility(source == null ? View.VISIBLE : View.GONE);
        titleView.setText(bookTitle.isEmpty() ? "漫画ビューアー" : bookTitle);
        spreadButton.setText(spreadMode == 0 ? "見開き:自動" : spreadMode == 1 ? "見開き:オン" : "見開き:オフ");
        directionButton.setText(rtl ? "右→左" : "左→右");
        updatePageLabel(page);
        if (source != null && !seeking) {
            seekBar.setMax(Math.max(0, source.count() - 1));
            seekBar.setProgress(page);
        }
    }

    private void updatePageLabel(int p) {
        if (source == null) {
            pageLabel.setText("— / —");
        } else {
            int end = Math.min(source.count(), p + displayedCount);
            if (displayedCount > 1 && end > p + 1) {
                pageLabel.setText((p + 1) + "–" + end + " / " + source.count());
            } else {
                pageLabel.setText((p + 1) + " / " + source.count());
            }
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (source != null && keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            nextPage();
            return true;
        }
        if (source != null && keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            prevPage();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ---------- ファイルを開く ----------

    private void openFiles() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/zip", "application/x-zip-compressed",
                "application/x-cbz", "application/vnd.comicbook+zip",
                "application/pdf", "image/*", "application/octet-stream"});
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(intent, REQ_OPEN_FILES);
        } catch (Exception e) {
            toast("ファイル選択を開けませんでした");
        }
    }

    private void openFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        try {
            startActivityForResult(intent, REQ_OPEN_FOLDER);
        } catch (Exception e) {
            toast("フォルダ選択を開けませんでした");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == REQ_SHELF && data.getData() != null) {
            Uri treeUri = data.getData();
            takePersistable(treeUri);
            getSharedPreferences("manga", MODE_PRIVATE).edit()
                    .putString("shelfUri", treeUri.toString()).apply();
            showShelf();
        } else if (requestCode == REQ_OPEN_FILES) {
            List<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    uris.add(data.getClipData().getItemAt(i).getUri());
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            for (Uri uri : uris) takePersistable(uri);
            if (!uris.isEmpty()) importUris(uris);
        } else if (requestCode == REQ_OPEN_FOLDER && data.getData() != null) {
            takePersistable(data.getData());
            importFolder(data.getData());
        }
    }

    private boolean handleIntent(Intent intent) {
        if (intent == null) return false;
        String action = intent.getAction();
        if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            List<Uri> uris = new ArrayList<>();
            uris.add(intent.getData());
            importUris(uris);
            return true;
        }
        if (Intent.ACTION_SEND.equals(action)) {
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri != null) {
                List<Uri> uris = new ArrayList<>();
                uris.add(uri);
                importUris(uris);
                return true;
            }
        }
        if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> uris = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (uris != null && !uris.isEmpty()) {
                importUris(uris);
                return true;
            }
        }
        return false;
    }

    private void showProgress(String message) {
        dismissProgress();
        progressDialog = new AlertDialog.Builder(this)
                .setMessage(message)
                .setCancelable(false)
                .create();
        progressDialog.show();
    }

    private void dismissProgress() {
        if (progressDialog != null) {
            progressDialog.dismiss();
            progressDialog = null;
        }
    }

    /** 選んだファイルをアプリ内に取り込んでから開く（続きから読めるようにするため） */
    private void importUris(final List<Uri> uris) {
        if (importing) return;
        importing = true;
        showProgress("読み込んでいます…");
        io.execute(() -> {
            try {
                File staging = new File(getFilesDir(), "import_tmp");
                deleteRecursively(staging);
                staging.mkdirs();

                String type;
                String title;
                String uriString = "";
                int startPage = 0;
                if (uris.size() == 1) {
                    Uri uri = uris.get(0);
                    String name = displayName(uri);
                    String lower = name.toLowerCase(Locale.ROOT);
                    String mime = getContentResolver().getType(uri);
                    if (lower.endsWith(".pdf") || "application/pdf".equals(mime)) {
                        type = "pdf";
                        copyUriToFile(uri, new File(staging, "book.bin"));
                    } else if (lower.endsWith(".zip") || lower.endsWith(".cbz")
                            || (mime != null && mime.contains("zip")) || (mime != null && mime.contains("cbz"))) {
                        type = "zip";
                        copyUriToFile(uri, new File(staging, "book.bin"));
                    } else {
                        type = "images";
                        File dir = new File(staging, "images");
                        dir.mkdirs();
                        copyUriToFile(uri, new File(dir, sanitize(name)));
                    }
                    title = stripExtension(name);
                    if ("zip".equals(type) || "pdf".equals(type)) {
                        uriString = uri.toString();
                        JSONObject past = findHistoryEntry(uriString, title);
                        // 途中まで読んでいた本は続きから、読了した本は最初から
                        if (past != null && "途中".equals(past.optString("status"))) {
                            startPage = past.optInt("page", 0);
                        }
                    }
                } else {
                    type = "images";
                    File dir = new File(staging, "images");
                    dir.mkdirs();
                    List<Uri> sorted = new ArrayList<>(uris);
                    Collections.sort(sorted, (a, b) -> naturalCompare(displayName(a), displayName(b)));
                    for (int i = 0; i < sorted.size(); i++) {
                        String prefix = String.format(Locale.ROOT, "%05d_", i);
                        copyUriToFile(sorted.get(i), new File(dir, prefix + sanitize(displayName(sorted.get(i)))));
                    }
                    title = "画像 " + sorted.size() + "枚";
                }
                finishImport(staging, type, title, uriString, startPage);
            } catch (Exception e) {
                main.post(() -> {
                    importing = false;
                    dismissProgress();
                    toast("開けませんでした: " + e.getMessage());
                });
            }
        });
    }

    private void importFolder(final Uri treeUri) {
        if (importing) return;
        importing = true;
        showProgress("フォルダを読み込んでいます…");
        io.execute(() -> {
            try {
                List<DocItem> images = new ArrayList<>();
                String rootId = DocumentsContract.getTreeDocumentId(treeUri);
                collectImages(treeUri, rootId, "", images);
                if (images.isEmpty()) throw new IOException("画像が見つかりませんでした");
                Collections.sort(images, (a, b) -> naturalCompare(a.path, b.path));

                File staging = new File(getFilesDir(), "import_tmp");
                deleteRecursively(staging);
                File dir = new File(staging, "images");
                dir.mkdirs();
                for (int i = 0; i < images.size(); i++) {
                    DocItem item = images.get(i);
                    String prefix = String.format(Locale.ROOT, "%05d_", i);
                    copyUriToFile(item.uri, new File(dir, prefix + sanitize(item.name)));
                }
                String title = displayName(treeUri);
                if (title == null || title.isEmpty()) title = "フォルダ";
                finishImport(staging, "images", title, "", 0);
            } catch (Exception e) {
                main.post(() -> {
                    importing = false;
                    dismissProgress();
                    toast("フォルダを開けませんでした: " + e.getMessage());
                });
            }
        });
    }

    private static class DocItem {
        Uri uri; String name; String path;
        DocItem(Uri uri, String name, String path) { this.uri = uri; this.name = name; this.path = path; }
    }

    private void collectImages(Uri treeUri, String parentId, String prefix, List<DocItem> out) {
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId);
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(childrenUri, new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null);
            if (cursor == null) return;
            while (cursor.moveToNext()) {
                String id = cursor.getString(0);
                String name = cursor.getString(1);
                String mime = cursor.getString(2);
                if (name == null) name = id;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    collectImages(treeUri, id, prefix + name + "/", out);
                } else if ((mime != null && mime.startsWith("image/")) || isImageName(name)) {
                    Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
                    out.add(new DocItem(docUri, name, prefix + name));
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private void finishImport(File staging, String type, String title,
                              String uriString, int startPage) throws IOException {
        // 中身が読めるか先に確かめる
        PageSource test = openSource(staging, type);
        int count = test.count();
        test.close();
        if (count <= 0) throw new IOException("ページが見つかりませんでした");

        File current = new File(getFilesDir(), "current");
        main.post(() -> {
            try {
                loadGeneration++;
                closeSource();
                deleteRecursively(current);
                if (!staging.renameTo(current)) throw new IOException("保存に失敗しました");
                bookType = type;
                bookTitle = title;
                currentUri = uriString;
                page = Math.max(0, Math.min(startPage, count - 1));
                pageHistory.clear();
                source = openSource(current, type);
                savePrefs();
                recordHistory(currentUri, bookTitle, bookType, page, count, true);
                importing = false;
                dismissProgress();
                menuVisible = false;
                showPage(page);
                updateChrome();
            } catch (Exception e) {
                importing = false;
                dismissProgress();
                toast("開けませんでした: " + e.getMessage());
            }
        });
    }

    private void restoreCurrentBook() {
        if (bookType == null || bookType.isEmpty()) return;
        File current = new File(getFilesDir(), "current");
        if (!current.exists()) return;
        try {
            source = openSource(current, bookType);
            if (source.count() <= 0) {
                closeSource();
                return;
            }
            if (page < 0 || page >= source.count()) page = 0;
            if ("zip".equals(bookType) || "pdf".equals(bookType)) {
                recordHistory(currentUri, bookTitle, bookType, page, source.count(), false);
            }
            menuVisible = false;
            showPageExact(page);
        } catch (Exception e) {
            closeSource();
        }
    }

    private PageSource openSource(File dir, String type) throws IOException {
        if ("pdf".equals(type)) return new PdfSource(new File(dir, "book.bin"));
        if ("zip".equals(type)) return new ZipSource(new File(dir, "book.bin"));
        File images = new File(dir, "images");
        File[] files = images.listFiles();
        List<File> list = new ArrayList<>();
        if (files != null) {
            for (File f : files) if (f.isFile() && isImageName(f.getName())) list.add(f);
        }
        Collections.sort(list, (a, b) -> naturalCompare(a.getName(), b.getName()));
        return new ImageFilesSource(list);
    }

    private void closeSource() {
        if (source != null) {
            try { source.close(); } catch (Exception ignored) { }
            source = null;
        }
    }

    private void savePrefs() {
        getSharedPreferences("manga", MODE_PRIVATE).edit()
                .putBoolean("rtl", rtl)
                .putInt("spreadMode", spreadMode)
                .putInt("page", page)
                .putString("title", bookTitle)
                .putString("type", bookType)
                .putString("uri", currentUri)
                .apply();
        if (source != null && ("zip".equals(bookType) || "pdf".equals(bookType))) {
            recordHistory(currentUri, bookTitle, bookType, page, source.count(), false);
        }
    }

    // ---------- ページ送り ----------

    private boolean spreadActive() {
        if (spreadMode == 1) return true;
        if (spreadMode == 2) return false;
        return mangaView.getWidth() > mangaView.getHeight();
    }

    private int normalizePage(int p) {
        if (source == null) return 0;
        p = Math.max(0, Math.min(p, source.count() - 1));
        // 見開き時は表紙(0)を単独にし、以降は 1-2, 3-4 … と組にする
        if (spreadActive() && p > 0 && p % 2 == 0) p--;
        return p;
    }

    private void showPage(int p) {
        showPage(p, true);
    }

    private void showPageExact(int p) {
        showPage(p, false);
    }

    private void showPage(int p, boolean normalize) {
        if (source == null) {
            updateChrome();
            return;
        }
        page = normalize ? normalizePage(p)
                : Math.max(0, Math.min(p, source.count() - 1));
        savePrefs();

        final int startPage = page;
        final boolean spread = spreadActive() && startPage > 0;
        final int want = spread ? 2 : 1;
        final int generation = ++loadGeneration;
        final PageSource src = source;
        final int maxDim = Math.max(mangaView.getWidth(), mangaView.getHeight());
        final int limit = maxDim > 0 ? Math.min(2600, Math.max(1200, maxDim * 2)) : 2000;

        io.execute(() -> {
            List<Bitmap> bitmaps = new ArrayList<>();
            try {
                for (int i = 0; i < want && startPage + i < src.count(); i++) {
                    Bitmap bmp = src.load(startPage + i, limit);
                    if (bmp != null) bitmaps.add(bmp);
                    // 横長のページ（見開き絵など）は単独表示
                    if (i == 0 && bmp != null && bmp.getWidth() > bmp.getHeight() * 1.15f) break;
                }
            } catch (Exception ignored) { }
            main.post(() -> {
                if (generation != loadGeneration) {
                    for (Bitmap b : bitmaps) b.recycle();
                    return;
                }
                if (bitmaps.isEmpty()) {
                    toast("このページを表示できませんでした");
                    return;
                }
                displayedCount = bitmaps.size();
                mangaView.setPages(bitmaps, rtl);
                updateChrome();
            });
        });
        updateChrome();
    }

    /** 見開き表示でも1ページだけ送る（組み合わせのずれ直し用） */
    private void shiftOnePage() {
        if (source == null) return;
        if (page + 1 >= source.count()) {
            toast("最後のページです");
            return;
        }
        pageHistory.push(page);
        showPageExact(page + 1);
    }

    private void nextPage() {
        if (source == null) return;
        int next = page + Math.max(1, displayedCount);
        if (next >= source.count()) {
            // 最終ページまで読んだら読了にして、本棚の次の巻へ進む
            recordHistory(currentUri, bookTitle, bookType,
                    source.count() - 1, source.count(), false);
            goNextBook();
            return;
        }
        pageHistory.push(page);
        showPageExact(next);
    }

    private void prevPage() {
        if (source == null) return;
        if (page <= 0) {
            toast("最初のページです");
            return;
        }
        if (!pageHistory.isEmpty()) {
            showPageExact(pageHistory.pop());
            return;
        }
        int prev = page - (spreadActive() && page > 1 ? 2 : 1);
        showPageExact(Math.max(0, prev));
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }


    // ---------- 履歴と本棚（途中／読了の印つき） ----------

    private void takePersistable(Uri uri) {
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
            // 保持できないURIでも、その場で開くことはできる
        }
    }

    private JSONArray loadHistory() {
        String json = getSharedPreferences("manga", MODE_PRIVATE).getString("history", "[]");
        try {
            return new JSONArray(json);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private JSONObject findHistoryEntry(String uri, String title) {
        JSONArray history = loadHistory();
        for (int i = 0; i < history.length(); i++) {
            JSONObject entry = history.optJSONObject(i);
            if (entry == null) continue;
            if (uri != null && !uri.isEmpty() && uri.equals(entry.optString("uri"))) return entry;
            if (title != null && title.equals(entry.optString("title"))) return entry;
        }
        return null;
    }

    /** 履歴に記録する。印は「未読」「途中」「読了」。読了は読み直しても消えない */
    private void recordHistory(String uri, String title, String type,
                               int page, int count, boolean moveToFront) {
        if (title == null || title.isEmpty() || count <= 0) return;
        try {
            JSONArray history = loadHistory();
            JSONObject entry = null;
            int foundIndex = -1;
            for (int i = 0; i < history.length(); i++) {
                JSONObject candidate = history.optJSONObject(i);
                if (candidate == null) continue;
                boolean sameUri = uri != null && !uri.isEmpty()
                        && uri.equals(candidate.optString("uri"));
                boolean sameTitle = title.equals(candidate.optString("title"));
                if (sameUri || sameTitle) {
                    entry = candidate;
                    foundIndex = i;
                    break;
                }
            }
            String previousStatus = entry == null ? "" : entry.optString("status");
            if (entry == null) entry = new JSONObject();
            if (uri != null && !uri.isEmpty()) entry.put("uri", uri);
            entry.put("title", title);
            entry.put("type", type);
            entry.put("page", page);
            entry.put("count", count);
            String status;
            if (page >= count - 1 || "読了".equals(previousStatus)) {
                status = "読了";
            } else if (page > 0) {
                status = "途中";
            } else {
                status = "未読";
            }
            entry.put("status", status);
            entry.put("updated", System.currentTimeMillis());

            JSONArray next = new JSONArray();
            if (moveToFront || foundIndex < 0) next.put(entry);
            for (int i = 0; i < history.length() && next.length() < 100; i++) {
                if (i == foundIndex) {
                    if (!moveToFront) next.put(entry);
                } else {
                    next.put(history.get(i));
                }
            }
            getSharedPreferences("manga", MODE_PRIVATE).edit()
                    .putString("history", next.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    private String historyLabel(JSONObject entry) {
        String status = entry.optString("status", "未読");
        String title = entry.optString("title");
        if ("途中".equals(status)) {
            return "【途中 " + (entry.optInt("page", 0) + 1) + "/"
                    + entry.optInt("count", 0) + "】" + title;
        }
        if ("読了".equals(status)) return "【読了】" + title;
        return title; // 未読には印を付けない
    }

    private void showHistory() {
        JSONArray history = loadHistory();
        List<JSONObject> entries = new ArrayList<>();
        for (int i = 0; i < history.length() && entries.size() < 10; i++) {
            JSONObject entry = history.optJSONObject(i);
            if (entry != null) entries.add(entry);
        }
        if (entries.isEmpty()) {
            toast("履歴はまだありません");
            return;
        }
        String[] labels = new String[entries.size()];
        for (int i = 0; i < entries.size(); i++) labels[i] = historyLabel(entries.get(i));
        new AlertDialog.Builder(this)
                .setTitle("履歴（最近の10件）")
                .setItems(labels, (dialog, which) -> {
                    String uri = entries.get(which).optString("uri");
                    if (uri == null || uri.isEmpty()) {
                        toast("元のファイルから一度開き直してください。次回から履歴で開けます");
                        return;
                    }
                    List<Uri> uris = new ArrayList<>();
                    uris.add(Uri.parse(uri));
                    importUris(uris);
                })
                .setNegativeButton("閉じる", null)
                .show();
    }

    private void chooseShelf() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        try {
            startActivityForResult(intent, REQ_SHELF);
        } catch (Exception e) {
            toast("フォルダ選択を開けませんでした");
        }
    }

    private String shelfUriString() {
        return getSharedPreferences("manga", MODE_PRIVATE).getString("shelfUri", "");
    }

    private void collectBooks(Uri treeUri, String parentId, String prefix, List<DocItem> out) {
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId);
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(childrenUri, new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null);
            if (cursor == null) return;
            while (cursor.moveToNext()) {
                String id = cursor.getString(0);
                String name = cursor.getString(1);
                String mime = cursor.getString(2);
                if (name == null) name = id;
                if (name.startsWith(".")) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    collectBooks(treeUri, id, prefix + name + "/", out);
                } else {
                    String lower = name.toLowerCase(Locale.ROOT);
                    if (lower.endsWith(".zip") || lower.endsWith(".cbz") || lower.endsWith(".pdf")) {
                        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
                        out.add(new DocItem(docUri, name, prefix + name));
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private List<DocItem> listShelfBooks() {
        List<DocItem> books = new ArrayList<>();
        String shelf = shelfUriString();
        if (shelf == null || shelf.isEmpty()) return books;
        Uri treeUri = Uri.parse(shelf);
        try {
            String rootId = DocumentsContract.getTreeDocumentId(treeUri);
            collectBooks(treeUri, rootId, "", books);
        } catch (Exception ignored) {
        }
        Collections.sort(books, (a, b) -> naturalCompare(a.path, b.path));
        return books;
    }

    private void showShelf() {
        if (shelfUriString().isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("本棚")
                    .setMessage("ZIPを置いているフォルダを選ぶと、一覧から開けて、"
                            + "最終ページで次の巻へ自動で進みます。")
                    .setPositiveButton("フォルダを選ぶ", (d, w) -> chooseShelf())
                    .setNegativeButton("閉じる", null)
                    .show();
            return;
        }
        showProgress("本棚を読み込んでいます…");
        io.execute(() -> {
            List<DocItem> books = listShelfBooks();
            main.post(() -> {
                dismissProgress();
                if (books.isEmpty()) {
                    new AlertDialog.Builder(this)
                            .setTitle("本棚")
                            .setMessage("フォルダにZIP/CBZ/PDFが見つかりませんでした。")
                            .setPositiveButton("フォルダを選び直す", (d, w) -> chooseShelf())
                            .setNegativeButton("閉じる", null)
                            .show();
                    return;
                }
                String[] labels = new String[books.size()];
                for (int i = 0; i < books.size(); i++) {
                    DocItem book = books.get(i);
                    JSONObject entry = findHistoryEntry(
                            book.uri.toString(), stripExtension(book.name));
                    labels[i] = entry == null
                            ? stripExtension(book.name)
                            : historyLabel(entry);
                }
                new AlertDialog.Builder(this)
                        .setTitle("本棚（" + books.size() + "冊）")
                        .setItems(labels, (dialog, which) -> {
                            List<Uri> uris = new ArrayList<>();
                            uris.add(books.get(which).uri);
                            importUris(uris);
                        })
                        .setNeutralButton("フォルダ変更", (d, w) -> chooseShelf())
                        .setNegativeButton("閉じる", null)
                        .show();
            });
        });
    }

    /** 最終ページの次送りで、本棚の次の巻を開く */
    private void goNextBook() {
        if (importing) return;
        if (shelfUriString().isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("最後のページです")
                    .setMessage("ZIPを置いているフォルダを本棚に登録すると、"
                            + "ここで次の巻へ自動で進みます。")
                    .setPositiveButton("フォルダを選ぶ", (d, w) -> chooseShelf())
                    .setNegativeButton("閉じる", null)
                    .show();
            return;
        }
        io.execute(() -> {
            List<DocItem> books = listShelfBooks();
            int index = -1;
            for (int i = 0; i < books.size(); i++) {
                DocItem book = books.get(i);
                if (book.uri.toString().equals(currentUri)
                        || stripExtension(book.name).equals(bookTitle)) {
                    index = i;
                    break;
                }
            }
            final int foundIndex = index;
            final int nextIndex = index + 1;
            main.post(() -> {
                if (foundIndex < 0) {
                    toast("最後のページです（本棚にこの本が見つかりません）");
                } else if (nextIndex >= books.size()) {
                    toast("最後のページです（次の巻はありません）");
                } else {
                    toast("次の巻へ: " + stripExtension(books.get(nextIndex).name));
                    List<Uri> uris = new ArrayList<>();
                    uris.add(books.get(nextIndex).uri);
                    importUris(uris);
                }
            });
        });
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        hideSystemBars();
        if (source != null) {
            // 回転後のサイズ確定を待ってから見開き判定し直す
            main.postDelayed(() -> showPageExact(page), 120);
        }
    }

    // ---------- 共通ヘルパー ----------

    private String displayName(Uri uri) {
        String name = null;
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri, null, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = cursor.getString(idx);
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        if (name == null || name.isEmpty()) {
            String segment = uri.getLastPathSegment();
            name = segment == null ? "book" : segment;
            int slash = name.lastIndexOf('/');
            if (slash >= 0) name = name.substring(slash + 1);
            int colon = name.lastIndexOf(':');
            if (colon >= 0) name = name.substring(colon + 1);
        }
        return name;
    }

    private void copyUriToFile(Uri uri, File dest) throws IOException {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("ファイルを読めませんでした");
        try {
            OutputStream out = new FileOutputStream(dest);
            try {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }

    private static String sanitize(String name) {
        String cleaned = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        return cleaned.isEmpty() ? "page.jpg" : cleaned;
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static boolean isImageName(String name) {
        // MacのAppleDouble（._ファイル）や隠しファイルは画像ではないので除く
        String base = name.substring(name.lastIndexOf('/') + 1);
        if (base.startsWith(".")) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                || lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".bmp")
                || lower.endsWith(".heic") || lower.endsWith(".heif") || lower.endsWith(".avif");
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    /** 数字を数値として比べる自然順（2 < 10 になる） */
    static int naturalCompare(String a, String b) {
        int ia = 0, ib = 0;
        while (ia < a.length() && ib < b.length()) {
            char ca = a.charAt(ia), cb = b.charAt(ib);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int startA = ia, startB = ib;
                while (ia < a.length() && Character.isDigit(a.charAt(ia))) ia++;
                while (ib < b.length() && Character.isDigit(b.charAt(ib))) ib++;
                String numA = a.substring(startA, ia).replaceFirst("^0+(?!$)", "");
                String numB = b.substring(startB, ib).replaceFirst("^0+(?!$)", "");
                if (numA.length() != numB.length()) return numA.length() - numB.length();
                int cmp = numA.compareTo(numB);
                if (cmp != 0) return cmp;
            } else {
                int cmp = Character.toLowerCase(ca) - Character.toLowerCase(cb);
                if (cmp != 0) return cmp;
                ia++;
                ib++;
            }
        }
        return (a.length() - ia) - (b.length() - ib);
    }

    private static Bitmap decodeSampled(InputStream boundsStream, InputStream dataStream, int maxDim) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeStream(boundsStream, null, bounds);
        BitmapFactory.Options opts = new BitmapFactory.Options();
        int sample = 1;
        int w = bounds.outWidth, h = bounds.outHeight;
        while (w / (sample * 2) >= 1 && h / (sample * 2) >= 1
                && Math.max(w, h) / (sample * 2) >= maxDim / 2) {
            sample *= 2;
        }
        opts.inSampleSize = sample;
        return BitmapFactory.decodeStream(dataStream, null, opts);
    }

    // ---------- ページ供給元 ----------

    private interface PageSource {
        int count();
        Bitmap load(int index, int maxDim) throws IOException;
        void close();
    }

    private static class ZipSource implements PageSource {
        private final ZipFile zip;
        private final List<ZipEntry> entries = new ArrayList<>();

        ZipSource(File file) throws IOException {
            zip = new ZipFile(file);
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry entry = en.nextElement();
                String name = entry.getName();
                if (entry.isDirectory()) continue;
                if (name.contains("__MACOSX") || name.endsWith(".DS_Store")) continue;
                if (isImageName(name)) entries.add(entry);
            }
            Collections.sort(entries, (a, b) -> naturalCompare(a.getName(), b.getName()));
        }

        @Override public int count() { return entries.size(); }

        @Override public Bitmap load(int index, int maxDim) throws IOException {
            ZipEntry entry = entries.get(index);
            InputStream bounds = zip.getInputStream(entry);
            InputStream data = zip.getInputStream(entry);
            try {
                return decodeSampled(bounds, data, maxDim);
            } finally {
                bounds.close();
                data.close();
            }
        }

        @Override public void close() {
            try { zip.close(); } catch (IOException ignored) { }
        }
    }

    private static class PdfSource implements PageSource {
        private final ParcelFileDescriptor fd;
        private final PdfRenderer renderer;

        PdfSource(File file) throws IOException {
            fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
            renderer = new PdfRenderer(fd);
        }

        @Override public int count() { return renderer.getPageCount(); }

        @Override public synchronized Bitmap load(int index, int maxDim) {
            PdfRenderer.Page page = renderer.openPage(index);
            try {
                float scale = (float) maxDim / Math.max(page.getWidth(), page.getHeight());
                if (scale > 3f) scale = 3f;
                int w = Math.max(1, Math.round(page.getWidth() * scale));
                int h = Math.max(1, Math.round(page.getHeight() * scale));
                Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                bmp.eraseColor(Color.WHITE);
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                return bmp;
            } finally {
                page.close();
            }
        }

        @Override public void close() {
            try { renderer.close(); } catch (Exception ignored) { }
            try { fd.close(); } catch (IOException ignored) { }
        }
    }

    private static class ImageFilesSource implements PageSource {
        private final List<File> files;
        ImageFilesSource(List<File> files) { this.files = files; }
        @Override public int count() { return files.size(); }

        @Override public Bitmap load(int index, int maxDim) throws IOException {
            File file = files.get(index);
            InputStream bounds = new FileInputStream(file);
            InputStream data = new FileInputStream(file);
            try {
                return decodeSampled(bounds, data, maxDim);
            } finally {
                bounds.close();
                data.close();
            }
        }

        @Override public void close() { }
    }

    // ---------- 表示ビュー ----------

    private static class MangaView extends View {
        interface Listener {
            void onTapZone(int zone);
            void onSwipeNext();
            void onSwipePrev();
        }

        private Listener listener;
        private List<Bitmap> pages = new ArrayList<>();
        private boolean rtl = true;
        private float zoom = 1f;
        private float offsetX = 0f;
        private float offsetY = 0f;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        private final GestureDetector gesture;
        private final ScaleGestureDetector scaler;
        private float lastTouchX, lastTouchY;
        private boolean dragging = false;

        MangaView(Context context) {
            super(context);
            setBackgroundColor(Color.BLACK);

            scaler = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector detector) {
                    float newZoom = Math.max(1f, Math.min(5f, zoom * detector.getScaleFactor()));
                    // ピンチ中心を保つようにずらす
                    float cx = detector.getFocusX() - getWidth() / 2f;
                    float cy = detector.getFocusY() - getHeight() / 2f;
                    float ratio = newZoom / zoom;
                    offsetX = cx - (cx - offsetX) * ratio;
                    offsetY = cy - (cy - offsetY) * ratio;
                    zoom = newZoom;
                    clampOffset();
                    invalidate();
                    return true;
                }
            });

            gesture = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent e) { return true; }

                @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                    if (listener == null) return true;
                    float x = e.getX();
                    int zone = x < getWidth() * 0.3f ? -1 : x > getWidth() * 0.7f ? 1 : 0;
                    listener.onTapZone(zone);
                    return true;
                }

                @Override public boolean onDoubleTap(MotionEvent e) {
                    if (zoom > 1.05f) {
                        zoom = 1f;
                        offsetX = 0f;
                        offsetY = 0f;
                    } else {
                        zoom = 2.2f;
                        offsetX = (getWidth() / 2f - e.getX()) * (zoom - 1f) / zoom;
                        offsetY = (getHeight() / 2f - e.getY()) * (zoom - 1f) / zoom;
                        clampOffset();
                    }
                    invalidate();
                    return true;
                }

                @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                    if (zoom > 1.05f || listener == null || e1 == null) return false;
                    float dx = e2.getX() - e1.getX();
                    if (Math.abs(dx) > 90 && Math.abs(vx) > 350) {
                        // 右→左読み: 右へ払うと次へ、左へ払うと前へ
                        boolean swipeRight = dx > 0;
                        if (rtl == swipeRight) listener.onSwipeNext();
                        else listener.onSwipePrev();
                        return true;
                    }
                    return false;
                }
            });
        }

        void setListener(Listener listener) { this.listener = listener; }

        void setPages(List<Bitmap> newPages, boolean rtlDirection) {
            List<Bitmap> old = pages;
            pages = newPages;
            rtl = rtlDirection;
            zoom = 1f;
            offsetX = 0f;
            offsetY = 0f;
            for (Bitmap b : old) {
                if (!newPages.contains(b) && !b.isRecycled()) b.recycle();
            }
            invalidate();
        }

        private float fitScale() {
            if (pages.isEmpty() || getWidth() == 0 || getHeight() == 0) return 1f;
            float totalW = 0f;
            float maxH = 0f;
            for (Bitmap b : pages) {
                totalW += b.getWidth();
                maxH = Math.max(maxH, b.getHeight());
            }
            return Math.min(getWidth() / totalW, getHeight() / maxH);
        }

        private void clampOffset() {
            if (pages.isEmpty()) return;
            float scale = fitScale() * zoom;
            float totalW = 0f;
            float maxH = 0f;
            for (Bitmap b : pages) {
                totalW += b.getWidth();
                maxH = Math.max(maxH, b.getHeight());
            }
            float maxOffX = Math.max(0f, (totalW * scale - getWidth()) / 2f);
            float maxOffY = Math.max(0f, (maxH * scale - getHeight()) / 2f);
            offsetX = Math.max(-maxOffX, Math.min(maxOffX, offsetX));
            offsetY = Math.max(-maxOffY, Math.min(maxOffY, offsetY));
            if (zoom <= 1.001f) {
                offsetX = 0f;
                offsetY = 0f;
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (pages.isEmpty()) return;
            float scale = fitScale() * zoom;
            float totalW = 0f;
            for (Bitmap b : pages) totalW += b.getWidth();
            float startX = (getWidth() - totalW * scale) / 2f + offsetX;

            // 右→左読みの見開きは、最初のページを右に置く
            List<Bitmap> order = new ArrayList<>(pages);
            if (rtl && order.size() > 1) Collections.reverse(order);

            float x = startX;
            for (Bitmap b : order) {
                float w = b.getWidth() * scale;
                float h = b.getHeight() * scale;
                float y = (getHeight() - h) / 2f + offsetY;
                canvas.drawBitmap(b, null,
                        new android.graphics.RectF(x, y, x + w, y + h), paint);
                x += w;
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            scaler.onTouchEvent(event);
            gesture.onTouchEvent(event);

            if (zoom > 1.05f && event.getPointerCount() == 1) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        lastTouchX = event.getX();
                        lastTouchY = event.getY();
                        dragging = true;
                        break;
                    case MotionEvent.ACTION_MOVE:
                        if (dragging) {
                            offsetX += event.getX() - lastTouchX;
                            offsetY += event.getY() - lastTouchY;
                            lastTouchX = event.getX();
                            lastTouchY = event.getY();
                            clampOffset();
                            invalidate();
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        dragging = false;
                        break;
                }
            }
            return true;
        }
    }
}
