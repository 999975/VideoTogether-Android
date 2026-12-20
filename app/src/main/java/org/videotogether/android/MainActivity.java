package org.videotogether.android;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.net.Uri;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import org.json.JSONObject;

import java.io.File;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.net.URI;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

public class MainActivity extends Activity {
    private ExoPlayer player;
    private SimpleCache videoCache;
    private PlayerView playerView;
    private FrameLayout videoContainer;
    private HorizontalScrollView fullscreenToolbar;
    private LinearLayout root, controls;
    private ScrollView controlsScroll;
    private boolean fullscreen = false;
    private int aspectPreset = 0; // 0=source, 1=16:9, 2=4:3
    private int scaleMode = 1; // 0=fit, 1=zoom, 2=stretch
    private float videoZoom = 1.0f;
    private float videoPanX = 0f, videoPanY = 0f;
    private EditText urlInput, roomInput, passwordInput, relayUrlInput, relayTokenInput;
    private Button retryButton;
    private volatile String relayEndpoint = "", relayToken = "";
    private TextView status;
    private OkHttpClient http;
    private volatile WebSocket socket;
    private volatile String role = "";
    private volatile int socketGeneration = 0;
    private int reconnectAttempts = 0;
    private volatile boolean leavingRoom = false;
    private Runnable reconnectTask;
    private String roomName = "", roomPassword = "";
    private final String tempUser = UUID.randomUUID().toString();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean applyingRemote = false;
    private final ConcurrentHashMap<String, String> m3u8ContentCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> m3u8FetchedAt = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> realUrlCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CountDownLatch> pendingPlaylistRequests = new ConcurrentHashMap<>();
    private String lastRequestedM3u8Url = "";
    // Server Unix time anchored to Android's monotonic clock at calibration.
    private volatile double serverClockAnchorServerSeconds = 0;
    private volatile long serverClockAnchorElapsedMs = 0;
    private volatile boolean serverClockSynced = false;
    // Latest host update timestamp and monotonic send time for the server's four-timestamp reply.
    private volatile double lastRoomUpdateSendLocalTimestamp = 0;
    private volatile long lastRoomUpdateSendElapsedMs = 0;

    private final Runnable roomHeartbeat = new Runnable() {
        @Override public void run() {
            if (!"master".equals(role) || socket == null || leavingRoom) return;
            sendRoomState();
            handler.postDelayed(this, 2000);
        }
    };

    private volatile String memberRoomUrl = "";
    private final Runnable memberHeartbeat = new Runnable() {
        @Override public void run() {
            if (!"member".equals(role) || socket == null || leavingRoom) return;
            sendMemberStatus();
            handler.postDelayed(this, 5000);
        }
    };

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable roundedBackground(int color, int strokeColor) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(14));
        if (strokeColor != Color.TRANSPARENT) drawable.setStroke(dp(1), strokeColor);
        return drawable;
    }

    private void addSectionLabel(String value) {
        TextView label = new TextView(this);
        label.setText(value);
        label.setTextColor(Color.rgb(148, 163, 184));
        label.setTextSize(12);
        label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        label.setLetterSpacing(0.08f);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(dp(2), dp(16), 0, dp(7));
        controls.addView(label, params);
    }

    private void styleInput(EditText input) {
        input.setSingleLine(true);
        input.setTextSize(14);
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(Color.rgb(125, 139, 160));
        input.setPadding(dp(14), 0, dp(14), 0);
        input.setBackground(roundedBackground(Color.rgb(24, 34, 53), Color.rgb(47, 62, 86)));
        input.setMinimumHeight(dp(50));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(50));
        params.setMargins(0, dp(3), 0, dp(7));
        controls.addView(input, params);
    }

    private void styleButton(Button button, int backgroundColor, int textColor) {
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setTextColor(textColor);
        button.setMinHeight(dp(48));
        button.setPadding(dp(12), dp(8), dp(12), dp(8));
        button.setBackground(roundedBackground(backgroundColor, Color.TRANSPARENT));
        button.setStateListAnimator(null);
    }

    private LinearLayout.LayoutParams buttonParams(int weight) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(48), weight);
        params.setMargins(dp(3), dp(3), dp(3), dp(3));
        return params;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final int page = Color.rgb(10, 15, 27);
        final int panel = Color.rgb(20, 29, 46);
        final int accent = Color.rgb(59, 130, 246);
        final int secondary = Color.rgb(39, 53, 75);
        getWindow().setStatusBarColor(page);
        getWindow().setNavigationBarColor(page);
        getWindow().getDecorView().setSystemUiVisibility(0);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(page);
        root.setPadding(dp(14), dp(8), dp(14), dp(10));

        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(14), dp(12), dp(14), dp(12));
        controls.setBackground(roundedBackground(panel, Color.rgb(34, 47, 68)));

        controlsScroll = new ScrollView(this);
        controlsScroll.setFillViewport(true);
        controlsScroll.setClipToPadding(false);
        controlsScroll.addView(controls, new ScrollView.LayoutParams(-1, -2));
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(-1, 0, 1.15f);
        scrollParams.setMargins(0, 0, 0, dp(10));
        root.addView(controlsScroll, scrollParams);

        TextView title = new TextView(this);
        title.setText("VideoTogether");
        title.setTextSize(25);
        title.setTextColor(Color.WHITE);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setGravity(Gravity.CENTER_VERTICAL);
        controls.addView(title, new LinearLayout.LayoutParams(-1, -2));

        TextView subtitle = new TextView(this);
        subtitle.setText("一起观看 · 实时同步 · 流畅播放");
        subtitle.setTextSize(12);
        subtitle.setTextColor(Color.rgb(148, 163, 184));
        LinearLayout.LayoutParams subtitleParams = new LinearLayout.LayoutParams(-1, -2);
        subtitleParams.setMargins(0, dp(3), 0, dp(8));
        controls.addView(subtitle, subtitleParams);

        addSectionLabel("视频播放");
        urlInput = new EditText(this);
        urlInput.setHint("粘贴视频直链（MP4 / m3u8）");
        styleInput(urlInput);
        String lastUrl = getPreferences(MODE_PRIVATE).getString("last_video_url", "");
        if (!lastUrl.isEmpty()) urlInput.setText(lastUrl);

        Button play = new Button(this);
        play.setText("▶   立即播放");
        styleButton(play, accent, Color.WHITE);
        LinearLayout.LayoutParams playParams = new LinearLayout.LayoutParams(-1, dp(50));
        playParams.setMargins(0, dp(3), 0, dp(3));
        controls.addView(play, playParams);

        retryButton = new Button(this);
        retryButton.setText("重新加载视频");
        styleButton(retryButton, secondary, Color.WHITE);
        retryButton.setVisibility(View.GONE);
        controls.addView(retryButton, new LinearLayout.LayoutParams(-1, dp(46)));

        addSectionLabel("画面调整");
        controls.addView(createDisplayControls(false), new LinearLayout.LayoutParams(-1, -2));

        addSectionLabel("HLS 中继设置（可选）");
        relayUrlInput = new EditText(this);
        relayUrlInput.setHint("中继服务器 HTTPS 地址");
        styleInput(relayUrlInput);

        relayTokenInput = new EditText(this);
        relayTokenInput.setHint("访问令牌（留空则关闭中继）");
        relayTokenInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        styleInput(relayTokenInput);

        Button saveRelay = new Button(this);
        saveRelay.setText("保存中继设置");
        styleButton(saveRelay, secondary, Color.WHITE);
        controls.addView(saveRelay, new LinearLayout.LayoutParams(-1, dp(46)));

        addSectionLabel("一起观看");
        roomInput = new EditText(this);
        roomInput.setHint("输入房间名称");
        styleInput(roomInput);

        passwordInput = new EditText(this);
        passwordInput.setHint("房间密码（可选）");
        passwordInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        styleInput(passwordInput);

        LinearLayout roomButtons = new LinearLayout(this);
        roomButtons.setOrientation(LinearLayout.HORIZONTAL);
        Button create = new Button(this);
        create.setText("创建房间");
        styleButton(create, accent, Color.WHITE);
        Button join = new Button(this);
        join.setText("加入房间");
        styleButton(join, secondary, Color.WHITE);
        Button exit = new Button(this);
        exit.setText("退出房间");
        styleButton(exit, secondary, Color.rgb(248, 113, 113));
        roomButtons.addView(create, buttonParams(1));
        roomButtons.addView(join, buttonParams(1));
        roomButtons.addView(exit, buttonParams(1));
        controls.addView(roomButtons, new LinearLayout.LayoutParams(-1, -2));

        status = new TextView(this);
        status.setText("就绪 · 自动预缓存上限 512 MB");
        status.setTextSize(12);
        status.setTextColor(Color.rgb(148, 163, 184));
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setPadding(dp(4), dp(12), dp(4), dp(4));
        controls.addView(status, new LinearLayout.LayoutParams(-1, -2));

        videoContainer = new FrameLayout(this);
        videoContainer.setBackgroundColor(Color.BLACK);
        playerView = new PlayerView(this);
        playerView.setBackgroundColor(Color.BLACK);
        playerView.setUseArtwork(true);
        videoContainer.addView(playerView, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        fullscreenToolbar = new HorizontalScrollView(this);
        fullscreenToolbar.setHorizontalScrollBarEnabled(false);
        fullscreenToolbar.setFillViewport(false);
        fullscreenToolbar.setBackground(roundedBackground(0xE6121D2B, Color.rgb(69, 183, 255)));
        fullscreenToolbar.addView(createDisplayControls(true),
                new HorizontalScrollView.LayoutParams(-2, -1));
        fullscreenToolbar.setVisibility(View.GONE);
        FrameLayout.LayoutParams toolbarParams = new FrameLayout.LayoutParams(-1, dp(56), Gravity.TOP);
        toolbarParams.setMargins(dp(8), dp(8), dp(8), 0);
        videoContainer.addView(fullscreenToolbar, toolbarParams);
        LinearLayout.LayoutParams playerParams = new LinearLayout.LayoutParams(-1, 0, 1f);
        playerParams.setMargins(0, 0, 0, dp(2));
        root.addView(videoContainer, playerParams);
        playerView.setControllerVisibilityListener((PlayerView.ControllerVisibilityListener) visibility -> {
            if (fullscreenToolbar != null) {
                fullscreenToolbar.setVisibility(fullscreen && visibility == View.VISIBLE ? View.VISIBLE : View.GONE);
            }
        });
        loadDisplaySettings();
        applyVideoLayout();
        setContentView(root);

        loadRelaySettings();
        initializePlayer();
        http = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .build();

        saveRelay.setOnClickListener(v -> saveRelaySettings());
        play.setOnClickListener(v -> startVideo());
        retryButton.setOnClickListener(v -> startVideo());
        // Do not attach a click listener to PlayerView: pausing must not exit fullscreen.
        create.setOnClickListener(v -> createRoom());
        join.setOnClickListener(v -> joinRoom());
        exit.setOnClickListener(v -> exitRoom());
    }


    private void enterFullscreen() {
        if (fullscreen) return;
        fullscreen = true;
        controlsScroll.setVisibility(View.GONE);
        fullscreenToolbar.setVisibility(View.GONE);
        // Remove the page's normal 14dp inset so video reaches every screen edge.
        root.setPadding(0, 0, 0, 0);
        root.setBackgroundColor(Color.BLACK);
        playerView.setBackgroundColor(Color.BLACK);
        // Fill the display; a small amount of the source image may be cropped.
        playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_ZOOM);
        videoContainer.setLayoutParams(new LinearLayout.LayoutParams(-1, -1));
        applyVideoLayout();
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
    }

    private void exitFullscreen() {
        if (!fullscreen) return;
        fullscreen = false;
        controlsScroll.setVisibility(View.VISIBLE);
        root.setPadding(dp(14), dp(8), dp(14), dp(10));
        root.setBackgroundColor(Color.rgb(10, 15, 27));
        playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        videoContainer.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1));
        fullscreenToolbar.setVisibility(View.GONE);
        videoZoom = 1.0f; videoPanX = 0f; videoPanY = 0f;
        applyVideoTransform();
        applyVideoLayout();
        getWindow().setStatusBarColor(Color.rgb(10, 15, 27));
        getWindow().setNavigationBarColor(Color.rgb(10, 15, 27));
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    @Override
    public void onBackPressed() {
        if (fullscreen) exitFullscreen();
        else super.onBackPressed();
    }


    private LinearLayout createDisplayControls(boolean compact) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(compact ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        int gap = compact ? dp(2) : dp(3);

        if (compact) {
            addDisplayButton(panel, "原始", () -> setAspectPreset(0), true);
            addDisplayButton(panel, "16:9", () -> setAspectPreset(1), true);
            addDisplayButton(panel, "4:3", () -> setAspectPreset(2), true);
            addDisplayButton(panel, "适应", () -> setScaleMode(0), true);
            addDisplayButton(panel, "铺满", () -> setScaleMode(1), true);
            addDisplayButton(panel, "拉伸", () -> setScaleMode(2), true);
            addDisplayButton(panel, "缩小", () -> changeZoom(-0.1f, 0, 0), true);
            addDisplayButton(panel, "放大", () -> changeZoom(0.1f, 0, 0), true);
            addDisplayButton(panel, "←", () -> changeZoom(0, -dp(24), 0), true);
            addDisplayButton(panel, "→", () -> changeZoom(0, dp(24), 0), true);
            addDisplayButton(panel, "↑", () -> changeZoom(0, 0, -dp(24)), true);
            addDisplayButton(panel, "↓", () -> changeZoom(0, 0, dp(24)), true);
            addDisplayButton(panel, "重置", () -> resetDisplay(), true);
            return panel;
        }

        LinearLayout ratios = new LinearLayout(this);
        ratios.setOrientation(LinearLayout.HORIZONTAL);
        addDisplayButton(ratios, "原始比例", () -> setAspectPreset(0), false);
        addDisplayButton(ratios, "16:9", () -> setAspectPreset(1), false);
        addDisplayButton(ratios, "4:3", () -> setAspectPreset(2), false);
        panel.addView(ratios, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout modes = new LinearLayout(this);
        modes.setOrientation(LinearLayout.HORIZONTAL);
        addDisplayButton(modes, "适应屏幕", () -> setScaleMode(0), false);
        addDisplayButton(modes, "铺满屏幕", () -> setScaleMode(1), false);
        addDisplayButton(modes, "拉伸画面", () -> setScaleMode(2), false);
        LinearLayout.LayoutParams modeParams = new LinearLayout.LayoutParams(-1, -2);
        modeParams.topMargin = gap;
        panel.addView(modes, modeParams);

        LinearLayout adjust = new LinearLayout(this);
        adjust.setOrientation(LinearLayout.HORIZONTAL);
        addDisplayButton(adjust, "缩小", () -> changeZoom(-0.1f, 0, 0), false);
        addDisplayButton(adjust, "放大", () -> changeZoom(0.1f, 0, 0), false);
        addDisplayButton(adjust, "左移", () -> changeZoom(0, -dp(24), 0), false);
        addDisplayButton(adjust, "右移", () -> changeZoom(0, dp(24), 0), false);
        addDisplayButton(adjust, "上移", () -> changeZoom(0, 0, -dp(24)), false);
        addDisplayButton(adjust, "下移", () -> changeZoom(0, 0, dp(24)), false);
        addDisplayButton(adjust, "重置", () -> resetDisplay(), false);
        LinearLayout.LayoutParams adjustParams = new LinearLayout.LayoutParams(-1, -2);
        adjustParams.topMargin = gap;
        panel.addView(adjust, adjustParams);
        return panel;
    }

    private void addDisplayButton(LinearLayout row, String label, Runnable action, boolean compact) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(compact ? 12 : 12);
        button.setTextColor(Color.WHITE);
        button.setMinHeight(dp(compact ? 42 : 38));
        button.setMinimumHeight(dp(compact ? 42 : 38));
        button.setPadding(dp(8), 0, dp(8), 0);
        button.setBackground(roundedBackground(0xFF29384D, 0xFF52657E));
        button.setStateListAnimator(null);
        button.setFocusable(true);
        button.setFocusableInTouchMode(true);
        button.setOnFocusChangeListener((view, focused) -> {
            button.setTextColor(focused ? Color.WHITE : 0xFFE0E8F2);
            button.setBackground(roundedBackground(
                    focused ? 0xFF087EBD : 0xFF29384D,
                    focused ? 0xFF8BD8FF : 0xFF52657E));
            if (focused && compact && fullscreenToolbar != null) {
                fullscreenToolbar.post(() -> {
                    int left = button.getLeft();
                    int right = button.getRight();
                    int scrollX = fullscreenToolbar.getScrollX();
                    int visibleRight = scrollX + fullscreenToolbar.getWidth();
                    if (left < scrollX) fullscreenToolbar.smoothScrollTo(left, 0);
                    else if (right > visibleRight) fullscreenToolbar.smoothScrollTo(
                            right - fullscreenToolbar.getWidth(), 0);
                });
            }
        });
        button.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams params = compact
                ? new LinearLayout.LayoutParams(dp(68), dp(48))
                : new LinearLayout.LayoutParams(0, dp(40), 1f);
        params.setMargins(dp(2), dp(2), dp(2), dp(2));
        row.addView(button, params);
    }

    private void loadDisplaySettings() {
        android.content.SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        aspectPreset = prefs.getInt("display_aspect", 0);
        scaleMode = prefs.getInt("display_scale_mode", 1);
        if (aspectPreset < 0 || aspectPreset > 2) aspectPreset = 0;
        if (scaleMode < 0 || scaleMode > 2) scaleMode = 1;
    }

    private void saveDisplaySettings() {
        getPreferences(MODE_PRIVATE).edit()
                .putInt("display_aspect", aspectPreset)
                .putInt("display_scale_mode", scaleMode)
                .apply();
    }

    private void setAspectPreset(int preset) {
        aspectPreset = preset;
        saveDisplaySettings();
        applyVideoLayout();
    }

    private void setScaleMode(int mode) {
        scaleMode = mode;
        saveDisplaySettings();
        applyVideoResizeMode();
    }

    private void applyVideoResizeMode() {
        if (playerView == null) return;
        int mode = scaleMode == 0 ? AspectRatioFrameLayout.RESIZE_MODE_FIT
                : scaleMode == 2 ? AspectRatioFrameLayout.RESIZE_MODE_FILL
                : AspectRatioFrameLayout.RESIZE_MODE_ZOOM;
        playerView.setResizeMode(mode);
        applyVideoTransform();
    }

    private void applyVideoLayout() {
        if (videoContainer == null || playerView == null) return;
        applyVideoResizeMode();
        videoContainer.post(() -> {
            if (videoContainer == null || playerView == null) return;
            int width = videoContainer.getWidth();
            int height = videoContainer.getHeight();
            if (width <= 0 || height <= 0) return;
            int targetWidth = width;
            int targetHeight = height;
            float ratio = aspectPreset == 1 ? 16f / 9f : aspectPreset == 2 ? 4f / 3f : 0f;
            if (ratio > 0f) {
                if ((float) width / height > ratio) targetWidth = (int) (height * ratio);
                else targetHeight = (int) (width / ratio);
            }
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    targetWidth, targetHeight, Gravity.CENTER);
            playerView.setLayoutParams(params);
            applyVideoTransform();
        });
    }

    private void changeZoom(float zoomDelta, float panXDelta, float panYDelta) {
        videoZoom = Math.max(1.0f, Math.min(3.0f, videoZoom + zoomDelta));
        videoPanX += panXDelta;
        videoPanY += panYDelta;
        applyVideoTransform();
    }

    private void resetDisplay() {
        videoZoom = 1.0f;
        videoPanX = 0f;
        videoPanY = 0f;
        applyVideoTransform();
    }

    private void applyVideoTransform() {
        if (playerView == null) return;
        View surface = playerView.getVideoSurfaceView();
        if (surface != null) {
            surface.setScaleX(videoZoom);
            surface.setScaleY(videoZoom);
            surface.setTranslationX(videoPanX);
            surface.setTranslationY(videoPanY);
        }
    }

    private SecretKey relayEncryptionKey() throws Exception {
        final String alias = "videotogether_relay_config";
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(alias)) return (SecretKey) store.getKey(alias, null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build());
        return generator.generateKey();
    }

    private void loadRelaySettings() {
        try {
            String stored = getSharedPreferences("relay_secure", MODE_PRIVATE).getString("config", "");
            if (!stored.isEmpty()) {
                byte[] all = Base64.decode(stored, Base64.NO_WRAP);
                byte[] iv = java.util.Arrays.copyOfRange(all, 0, 12);
                byte[] encrypted = java.util.Arrays.copyOfRange(all, 12, all.length);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, relayEncryptionKey(), new GCMParameterSpec(128, iv));
                String[] values = new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8).split("\\n", 2);
                relayEndpoint = values.length > 0 ? values[0] : "";
                relayToken = values.length > 1 ? values[1] : "";
            }
        } catch (Exception e) {
            relayEndpoint = ""; relayToken = "";
        }
        if (relayUrlInput != null) relayUrlInput.setText(relayEndpoint);
        if (relayTokenInput != null) relayTokenInput.setText(relayToken);
    }

    private void saveRelaySettings() {
        String endpoint = relayUrlInput.getText().toString().trim().replaceAll("/+$", "");
        String token = relayTokenInput.getText().toString().trim();
        if (!endpoint.isEmpty()) {
            Uri parsedEndpoint = Uri.parse(endpoint);
            boolean validOrigin = "https".equalsIgnoreCase(parsedEndpoint.getScheme())
                    && parsedEndpoint.getHost() != null
                    && !parsedEndpoint.getHost().isEmpty()
                    && (parsedEndpoint.getPath() == null || parsedEndpoint.getPath().isEmpty()
                        || "/".equals(parsedEndpoint.getPath()))
                    && parsedEndpoint.getQuery() == null
                    && parsedEndpoint.getFragment() == null
                    && parsedEndpoint.getUserInfo() == null;
            if (!validOrigin || token.length() < 32) {
                status.setText("中继地址必须是 HTTPS 域名根地址（不能包含路径、参数或片段），令牌至少 32 个字符；也可将两项留空关闭中继。");
                return;
            }
        }
        if (endpoint.isEmpty()) token = "";
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, relayEncryptionKey());
            byte[] encrypted = cipher.doFinal((endpoint + "\n" + token).getBytes(StandardCharsets.UTF_8));
            byte[] iv = cipher.getIV();
            byte[] all = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(encrypted, 0, all, iv.length, encrypted.length);
            getSharedPreferences("relay_secure", MODE_PRIVATE).edit()
                    .putString("config", Base64.encodeToString(all, Base64.NO_WRAP)).apply();
            relayEndpoint = endpoint;
            relayToken = token;
            status.setText(endpoint.isEmpty() ? "已关闭 HLS 中继。" : "中继设置已加密保存；重新播放视频后生效。");
        } catch (Exception e) {
            status.setText("保存中继设置失败：" + e.getMessage());
        }
    }

    private final class RelayRoutingDataSource implements DataSource {
        private final DataSource original;
        private DataSource active;
        RelayRoutingDataSource(DataSource original) { this.original = original; }

        @Override public void addTransferListener(TransferListener listener) {
            original.addTransferListener(listener);
        }

        @Override public long open(DataSpec spec) throws IOException {
            String endpoint = relayEndpoint;
            String token = relayToken;
            String sourceUrl = spec.uri.toString();
            if (endpoint.isEmpty() || token.isEmpty()) {
                active = original;
                return active.open(spec);
            }
            try {
                boolean alreadyRelayed = sourceUrl.startsWith(endpoint + "/");
                String routed = alreadyRelayed ? sourceUrl
                        : endpoint + "/proxy?url=" + URLEncoder.encode(sourceUrl, "UTF-8");
                androidx.media3.datasource.DefaultHttpDataSource.Factory factory =
                        new androidx.media3.datasource.DefaultHttpDataSource.Factory()
                                .setConnectTimeoutMs(15000)
                                .setReadTimeoutMs(30000)
                                .setDefaultRequestProperties(Collections.singletonMap("Authorization", "Bearer " + token));
                active = factory.createDataSource();
                DataSpec routedSpec = spec.buildUpon().setUri(Uri.parse(routed)).build();
                return active.open(routedSpec);
            } catch (Exception e) {
                if (e instanceof IOException) throw (IOException) e;
                throw new IOException("无法构建中继请求", e);
            }
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            return active.read(buffer, offset, length);
        }
        @Override public Uri getUri() { return active == null ? null : active.getUri(); }
        @Override public Map<String, List<String>> getResponseHeaders() {
            return active == null ? Collections.emptyMap() : active.getResponseHeaders();
        }
        @Override public void close() throws IOException {
            if (active != null) { active.close(); active = null; }
        }
    }

    private void initializePlayer() {
        File cacheDir = new File(getCacheDir(), "video_prefetch");
        videoCache = new SimpleCache(cacheDir,
                new LeastRecentlyUsedCacheEvictor(512L * 1024L * 1024L),
                new StandaloneDatabaseProvider(this));
        DataSource.Factory upstream = new DefaultDataSource.Factory(this);
        DataSource.Factory roomAwareUpstream = () -> new RoomRelayDataSource(new RelayRoutingDataSource(upstream.createDataSource()));
        CacheDataSource.Factory cacheFactory = new CacheDataSource.Factory()
                .setCache(videoCache)
                .setUpstreamDataSourceFactory(roomAwareUpstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(15000, 60000, 1500, 3000).build();
        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(cacheFactory))
                .setLoadControl(loadControl).build();
        playerView.setPlayer(player);
        playerView.setUseController(true);
        playerView.setControllerShowTimeoutMs(5000);
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
        player.addListener(new Player.Listener() {
            @Override public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_BUFFERING) status.setText("正在缓冲视频…");
                else if (state == Player.STATE_READY) {
                    retryButton.setVisibility(View.GONE);
                    status.setText("播放就绪；自动预缓存已启用（上限 512 MB）。");
                }
                else if (state == Player.STATE_ENDED) status.setText("播放结束。");
            }
            @Override public void onPlayerError(androidx.media3.common.PlaybackException error) {
                retryButton.setVisibility(View.VISIBLE);
                status.setText("播放失败（错误代码 " + error.errorCode + "）：" +
                        (error.getMessage() == null ? "未知错误" : error.getMessage()) +
                        "。请检查直链、网络或中继设置后重试。");
            }
        });
    }

    private void startVideo() {
        String url = urlInput.getText().toString().trim();
        if (!(url.startsWith("https://") || url.startsWith("http://"))) {
            status.setText("请输入有效的 http/https MP4 或 m3u8 视频直链。");
            return;
        }
        getPreferences(MODE_PRIVATE).edit().putString("last_video_url", url).apply();
        retryButton.setVisibility(View.GONE);
        player.setMediaItem(MediaItem.fromUri(url));
        player.prepare();
        player.play();
        enterFullscreen();
        if ("master".equals(role)) sendRoomState();
    }

    private void createRoom() {
        String name = roomInput.getText().toString().trim();
        if (name.isEmpty()) { status.setText("请先填写房间名称。"); return; }
        roomName = name;
        roomPassword = passwordInput.getText().toString();
        role = "master";
        connectSocket();
        status.setText("正在创建房间并连接 VideoTogether 服务…");
    }

    private void joinRoom() {
        String name = roomInput.getText().toString().trim();
        if (name.isEmpty()) { status.setText("请先填写房间名称。"); return; }
        roomName = name;
        roomPassword = passwordInput.getText().toString();
        role = "member";
        connectSocket();
        status.setText("正在加入房间…");
    }

    private void connectSocket() {
        // A user-initiated create/join starts a new room session. Clear relay
        // state here, not in connectSocketInternal(), which is also used by
        // automatic reconnects and must preserve the current room playback.
        clearRoomRelayState();
        memberRoomUrl = "";
        leavingRoom = false;
        reconnectAttempts = 0;
        if (reconnectTask != null) handler.removeCallbacks(reconnectTask);
        connectSocketInternal();
    }

    private void connectSocketInternal() {
        final int generation = ++socketGeneration;
        WebSocket previous = socket;
        socket = null;
        if (previous != null) previous.cancel();

        Request request = new Request.Builder()
                .url("wss://vt.panghair.com:5000/ws?language=zh-cn").build();
        WebSocket newSocket = http.newWebSocket(request, new WebSocketListener() {
            @Override public void onOpen(WebSocket webSocket, Response response) {
                runOnUiThread(() -> {
                    if (generation != socketGeneration || leavingRoom || role.isEmpty()) {
                        webSocket.close(1000, "stale connection");
                        return;
                    }
                    socket = webSocket;
                    syncServerClock();
                    reconnectAttempts = 0;
                    if (reconnectTask != null) handler.removeCallbacks(reconnectTask);
                    if ("member".equals(role)) {
                        try {
                            JSONObject data = new JSONObject();
                            data.put("name", roomName);
                            data.put("password", roomPassword);
                            sendMessage("/room/join", data);
                        } catch (Exception ignored) { }
                    } else {
                        sendRoomState();
                    }
                    handler.removeCallbacks(roomHeartbeat);
                    handler.removeCallbacks(memberHeartbeat);
                    if ("master".equals(role)) {
                        handler.postDelayed(roomHeartbeat, 2000);
                    }
                    status.setText("已连接 VideoTogether 房间服务。");
                });
            }
            @Override public void onMessage(WebSocket webSocket, String message) {
                if (generation != socketGeneration || leavingRoom) return;
                String[] lines = message.split("\\n");
                for (String line : lines) handleRoomMessage(line);
            }
            @Override public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                runOnUiThread(() -> {
                    if (generation != socketGeneration || leavingRoom || role.isEmpty()) return;
                    if (socket == webSocket) socket = null;
                    status.setText("房间连接中断：" + t.getMessage());
                    scheduleRoomReconnect();
                });
            }
            @Override public void onClosed(WebSocket webSocket, int code, String reason) {
                runOnUiThread(() -> {
                    if (generation != socketGeneration || leavingRoom || role.isEmpty()) return;
                    if (socket == webSocket) socket = null;
                    status.setText("房间连接已关闭，准备重新连接…");
                    scheduleRoomReconnect();
                });
            }
        });
        socket = newSocket;
    }

    private void scheduleRoomReconnect() {
        if (leavingRoom || role.isEmpty() || isFinishing()) return;
        if (reconnectTask != null) handler.removeCallbacks(reconnectTask);
        int exponent = Math.min(reconnectAttempts, 5);
        long delayMs = Math.min(30000L, 1000L * (1L << exponent));
        reconnectAttempts++;
        status.setText("房间连接中断，" + (delayMs / 1000) + " 秒后自动重连（第 " + reconnectAttempts + " 次）…");
        reconnectTask = this::connectSocketInternal;
        handler.postDelayed(reconnectTask, delayMs);
    }

    private void sendMessage(String method, JSONObject data) {
        try {
            JSONObject msg = new JSONObject();
            msg.put("method", method);
            msg.put("data", data);
            if (socket != null) socket.send(msg.toString());
        } catch (Exception e) {
            status.setText("发送房间消息失败：" + e.getMessage());
        }
    }

    private void sendRoomState() {
        if (socket == null || !"master".equals(role) || player == null) return;
        try {
            JSONObject data = new JSONObject();
            // Sync the media item actually loaded by ExoPlayer, not an
            // editable URL field that may contain an unplayed next video.
            String url = "";
            if (player.getCurrentMediaItem() != null
                    && player.getCurrentMediaItem().localConfiguration != null) {
                url = player.getCurrentMediaItem().localConfiguration.uri.toString();
            }
            data.put("tempUser", tempUser);
            data.put("password", roomPassword);
            data.put("name", roomName);
            data.put("playbackRate", player.getPlaybackParameters().speed);
            data.put("currentTime", Math.max(0, player.getCurrentPosition()) / 1000.0);
            data.put("paused", !player.getPlayWhenReady());
            data.put("url", url);
            data.put("lastUpdateClientTime", System.currentTimeMillis() / 1000.0);
            data.put("duration", player.getDuration() > 0 ? player.getDuration() / 1000.0 : 0);
            data.put("protected", !roomPassword.isEmpty());
            data.put("videoTitle", "VideoTogether Android");
            double sendLocalTimestamp = System.currentTimeMillis() / 1000.0;
            lastRoomUpdateSendLocalTimestamp = sendLocalTimestamp;
            lastRoomUpdateSendElapsedMs = android.os.SystemClock.elapsedRealtime();
            data.put("sendLocalTimestamp", sendLocalTimestamp);
            data.put("m3u8Url", isM3u8Url(url) ? url : "");
            sendMessage("/room/update", data);
        } catch (Exception e) {
            status.setText("同步房间状态失败：" + e.getMessage());
        }
    }

    private void sendMemberStatus() {
        if (socket == null || !"member".equals(role) || leavingRoom) return;
        try {
            JSONObject data = new JSONObject();
            data.put("password", roomPassword);
            data.put("roomName", roomName);
            data.put("sendLocalTimestamp", System.currentTimeMillis() / 1000.0);
            data.put("userId", tempUser);
            // A paused member is not actively loading, even if ExoPlayer
            // still reports BUFFERING while waiting for data.
            data.put("isLoadding", player != null
                    && player.getPlayWhenReady()
                    && player.getPlaybackState() == Player.STATE_BUFFERING);
            data.put("currentUrl", memberRoomUrl);
            sendMessage("/room/update_member", data);
        } catch (Exception e) {
            status.setText("更新成员状态失败：" + e.getMessage());
        }
    }

    private void handleRoomClockReply(JSONObject data) {
        // The official server echoes T1 and supplies server receive/send times (T2/T3).
        double t1 = data.optDouble("sendLocalTimestamp", 0);
        double t2 = data.optDouble("receiveServerTimestamp", 0);
        double t3 = data.optDouble("sendServerTimestamp", 0);
        long sentElapsed = lastRoomUpdateSendElapsedMs;
        long receivedElapsed = android.os.SystemClock.elapsedRealtime();
        if (t1 <= 0 || t2 <= 0 || t3 <= 0 || sentElapsed <= 0
                || Math.abs(t1 - lastRoomUpdateSendLocalTimestamp) > 0.001) return;
        long rttMs = receivedElapsed - sentElapsed;
        if (rttMs < 0 || rttMs > 10000 || t3 < t2) return;
        // Estimate client receive wall time from T1 + monotonic RTT, so a wall-clock
        // adjustment during the request cannot corrupt the four-timestamp calculation.
        double t4 = t1 + rttMs / 1000.0;
        double offset = ((t2 - t1) + (t3 - t4)) / 2.0;
        double serverNowAtReceive = t4 + offset;
        if (!Double.isFinite(serverNowAtReceive) || serverNowAtReceive <= 0) return;
        serverClockAnchorServerSeconds = serverNowAtReceive;
        serverClockAnchorElapsedMs = receivedElapsed;
        serverClockSynced = true;
    }

    private void handleRoomMessage(String raw) {
        try {
            JSONObject msg = new JSONObject(raw);
            String method = msg.optString("method", "");
            JSONObject relayData = msg.optJSONObject("data");
            if ("replay_timestamp".equals(method) && relayData != null) {
                handleRoomClockReply(relayData);
                return;
            }
            if ("m3u8_req".equals(method) && relayData != null) {
                if ("master".equals(role)) fetchAndReplyM3u8(relayData.optString("m3u8Url", ""));
                return;
            }
            if ("url_req".equals(method) && relayData != null) {
                if ("master".equals(role)) fetchAndReplyRealUrl(
                        relayData.optString("m3u8Url", ""),
                        relayData.optInt("idx", -1),
                        relayData.optString("origin", ""));
                return;
            }
            if ("m3u8_resp".equals(method) && relayData != null) {
                String requestedUrl = relayData.optString("m3u8Url", "");
                String content = relayData.optString("content", "");
                if (!requestedUrl.isEmpty() && !content.isEmpty()) cacheM3u8Content(requestedUrl, content);
                CountDownLatch waiting = pendingPlaylistRequests.get(requestedUrl);
                if (waiting != null) waiting.countDown();
                return;
            }
            if ("url_resp".equals(method) && relayData != null) {
                String origin = relayData.optString("origin", "");
                String real = relayData.optString("real", "");
                if (!origin.isEmpty() && !real.isEmpty()) realUrlCache.put(origin, real);
                return;
            }
            // The official server returns errors using the original request
            // method (including /room/join). Handle errors before requiring data,
            // otherwise wrong passwords and missing rooms are silently ignored.
            if (msg.has("errorMessage")) {
                String error = msg.optString("errorMessage", "未知房间错误");
                runOnUiThread(() -> status.setText("房间操作失败：" + error));
                return;
            }
            if (!"/room/update".equals(method) && !"/room/join".equals(method)
                    && !"/room/update_member".equals(method)) {
                return;
            }
            JSONObject data = msg.optJSONObject("data");
            if (data == null) return;
            // Official VideoTogether RoomResponse wraps the actual room
            // snapshot in data.room for join, host updates and member updates.
            JSONObject roomData = data.optJSONObject("room");
            if (roomData == null) roomData = data;
            final JSONObject stateData = roomData;
            runOnUiThread(() -> {
                if ("member".equals(role)) {
                    memberRoomUrl = stateData.optString("url", memberRoomUrl);
                    applyRemoteState(stateData);
                    if ("/room/join".equals(method)) {
                        handler.removeCallbacks(memberHeartbeat);
                        sendMemberStatus();
                        handler.postDelayed(memberHeartbeat, 5000);
                    }
                } else {
                    status.setText("房间已建立：" + roomName + "（房主）");
                }
            });
        } catch (Exception ignored) { }
    }

    // Estimate the VideoTogether server clock using a midpoint sample. The
    // request round-trip is accounted for, so ordinary network latency does
    // not become a false clock offset. This is refreshed after each reconnect.
    private void syncServerClock() {
        if (http == null) return;
        // Take several samples and keep the shortest round trip. This reduces
        // midpoint error caused by transient network queueing.
        syncServerClockSample(0, Long.MAX_VALUE, 0, 0);
    }

    private void syncServerClockSample(int sample, long bestRttMs,
                                       double bestServerSeconds, long bestMidpointElapsedMs) {
        if (sample >= 3) {
            // Do not let an older HTTP sample overwrite a newer WebSocket
            // four-timestamp calibration received while these samples were running.
            if (bestServerSeconds > 0 && bestMidpointElapsedMs > serverClockAnchorElapsedMs) {
                serverClockAnchorServerSeconds = bestServerSeconds;
                serverClockAnchorElapsedMs = bestMidpointElapsedMs;
                serverClockSynced = true;
            }
            return;
        }
        final long requestStart = android.os.SystemClock.elapsedRealtime();
        Request request = new Request.Builder()
                .url("https://vt.panghair.com:5000/timestamp")
                .header("User-Agent", "VideoTogether-Android/1.0")
                .build();
        http.newCall(request).enqueue(new okhttp3.Callback() {
            @Override public void onFailure(okhttp3.Call call, IOException e) {
                syncServerClockSample(sample + 1, bestRttMs,
                        bestServerSeconds, bestMidpointElapsedMs);
            }
            @Override public void onResponse(okhttp3.Call call, Response response) {
                long nextBestRtt = bestRttMs;
                double nextBestServerSeconds = bestServerSeconds;
                long nextBestMidpointElapsedMs = bestMidpointElapsedMs;
                try (Response res = response) {
                    if (res.isSuccessful() && res.body() != null) {
                        JSONObject body = new JSONObject(res.body().string());
                        double serverTimestamp = body.optDouble("timestamp", 0);
                        long requestEnd = android.os.SystemClock.elapsedRealtime();
                        long rtt = requestEnd - requestStart;
                        if (serverTimestamp > 0 && rtt >= 0 && rtt < nextBestRtt) {
                            nextBestRtt = rtt;
                            nextBestServerSeconds = serverTimestamp;
                            nextBestMidpointElapsedMs = requestStart + rtt / 2;
                        }
                    }
                } catch (Exception ignored) { }
                syncServerClockSample(sample + 1, nextBestRtt,
                        nextBestServerSeconds, nextBestMidpointElapsedMs);
            }
        });
    }

    private void applyRemoteState(JSONObject data) {
        String remoteM3u8 = data.optString("m3u8Url", "");
        String remoteUrl = remoteM3u8.isEmpty() ? data.optString("url", "") : remoteM3u8;
        if (remoteUrl.isEmpty()) return;
        if (isM3u8Url(remoteUrl) && !remoteUrl.equals(lastRequestedM3u8Url)) {
            lastRequestedM3u8Url = remoteUrl;
            sendMessage("m3u8_req", jsonData("m3u8Url", remoteUrl));
        }
        // Compare against the actual player item, not the text field: the
        // field may contain a saved URL even though no media is prepared yet.
        String currentPlayerUrl = "";
        if (player.getCurrentMediaItem() != null
                && player.getCurrentMediaItem().localConfiguration != null) {
            currentPlayerUrl = player.getCurrentMediaItem().localConfiguration.uri.toString();
        }
        if (!remoteUrl.equals(currentPlayerUrl)) {
            urlInput.setText(remoteUrl);
            player.setMediaItem(MediaItem.fromUri(remoteUrl));
            player.prepare();
            // A member may start playback from a room update without pressing
            // the local Play button; apply the same automatic fullscreen mode.
            enterFullscreen();
        }
        boolean paused = data.optBoolean("paused", true);
        // The server clock offset is calibrated on WebSocket connection using
        // the official /timestamp endpoint and monotonic device elapsed time.
        double roomPosition = Math.max(0, data.optDouble("currentTime", 0));
        // Room.currentTime is sampled on the host, while lastUpdateServerTime
        // is stamped by the server when it accepts the update. Advance the
        // position by the estimated transit age so members do not consistently
        // trail the host. Bound the correction to reject stale/outlier packets.
        double updateServerTime = data.optDouble("lastUpdateServerTime", 0);
        if (!paused && serverClockSynced && updateServerTime > 0) {
            double estimatedServerNow = serverClockAnchorServerSeconds
                    + (android.os.SystemClock.elapsedRealtime() - serverClockAnchorElapsedMs) / 1000.0;
            double ageSeconds = Math.max(0, Math.min(10, estimatedServerNow - updateServerTime));
            roomPosition += ageSeconds * Math.max(0.25, Math.min(4.0,
                    data.optDouble("playbackRate", 1.0)));
        }
        long target = (long) (roomPosition * 1000);
        if (Math.abs(player.getCurrentPosition() - target) > 1800) {
            player.seekTo(Math.max(0, target));
        }
        float speed = (float) data.optDouble("playbackRate", 1.0);
        if (speed >= 0.25f && speed <= 4.0f) player.setPlaybackSpeed(speed);
        if (paused) player.pause(); else player.play();
        status.setText("已同步房间：" + roomName + "（成员）");
    }



    // Members consume playlist text relayed by the room host. Segment bytes
    // still come from the original URLs; this is not a media-byte proxy.
    private final class RoomRelayDataSource implements DataSource {
        private final DataSource upstream;
        private java.io.InputStream playlistStream;
        private android.net.Uri openedUri;
        private long playlistBytesRemaining = -1;

        RoomRelayDataSource(DataSource upstream) { this.upstream = upstream; }

        @Override public void addTransferListener(TransferListener listener) {
            upstream.addTransferListener(listener);
        }

        @Override public long open(DataSpec dataSpec) throws IOException {
            String url = dataSpec.uri.toString();
            final int requestGeneration = socketGeneration;
            if ("member".equals(role) && isM3u8Url(url)) {
                if (leavingRoom) throw new IOException("房间已退出，取消 HLS 播放列表请求");
                String content = getFreshM3u8Content(url);
                if (content == null || content.isEmpty()) {
                    CountDownLatch latch = new CountDownLatch(1);
                    CountDownLatch existing = pendingPlaylistRequests.putIfAbsent(url, latch);
                    CountDownLatch waitFor = existing == null ? latch : existing;
                    if (existing == null) sendMessage("m3u8_req", jsonData("m3u8Url", url));
                    try {
                        if (!waitFor.await(12, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new IOException("等待房主转发 HLS 播放列表超时");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("等待 HLS 播放列表被中断", e);
                    } finally {
                        pendingPlaylistRequests.remove(url, waitFor);
                    }
                    if (requestGeneration != socketGeneration || leavingRoom || !"member".equals(role)) {
                        throw new IOException("房间已切换，取消旧的 HLS 播放列表请求");
                    }
                    content = getFreshM3u8Content(url);
                }
                if (content == null || content.isEmpty()) throw new IOException("房主未返回 HLS 播放列表");
                byte[] bytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                long position = Math.max(0, dataSpec.position);
                if (position > bytes.length) throw new IOException("HLS 播放列表请求位置超出内容长度");
                playlistStream = new ByteArrayInputStream(bytes);
                long skipped = playlistStream.skip(position);
                if (skipped != position) throw new IOException("无法定位 HLS 播放列表读取位置");
                long available = bytes.length - position;
                playlistBytesRemaining = dataSpec.length == androidx.media3.common.C.LENGTH_UNSET
                        ? available : Math.min(available, dataSpec.length);
                playlistStream = new LimitedInputStream(playlistStream, playlistBytesRemaining);
                openedUri = dataSpec.uri;
                return playlistBytesRemaining;
            }
            return upstream.open(dataSpec);
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (playlistStream != null) {
                int count = playlistStream.read(buffer, offset, length);
                return count == -1 ? -1 : count;
            }
            return upstream.read(buffer, offset, length);
        }

        @Override public android.net.Uri getUri() {
            return playlistStream != null ? openedUri : upstream.getUri();
        }

        @Override public Map<String, List<String>> getResponseHeaders() {
            return playlistStream != null ? Collections.emptyMap() : upstream.getResponseHeaders();
        }

        @Override public void close() throws IOException {
            if (playlistStream != null) {
                playlistStream.close();
                playlistStream = null;
                openedUri = null;
                playlistBytesRemaining = -1;
            } else {
                upstream.close();
            }
        }
    }

    private static final class LimitedInputStream extends java.io.InputStream {
        private final java.io.InputStream delegate;
        private long remaining;

        LimitedInputStream(java.io.InputStream delegate, long limit) {
            this.delegate = delegate;
            this.remaining = Math.max(0, limit);
        }

        @Override public int read() throws IOException {
            if (remaining <= 0) return -1;
            int value = delegate.read();
            if (value >= 0) remaining--;
            return value;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (remaining <= 0) return -1;
            int allowed = (int) Math.min((long) length, remaining);
            int count = delegate.read(buffer, offset, allowed);
            if (count > 0) remaining -= count;
            return count;
        }

        @Override public void close() throws IOException { delegate.close(); }
    }

    // Live HLS playlists change frequently. Use a short cache window so
    // members do not repeatedly receive stale live-playlist snapshots.
    // elapsedRealtime is monotonic and is unaffected by wall-clock changes.
    private String getFreshM3u8Content(String url) {
        Long fetchedAt = m3u8FetchedAt.get(url);
        if (fetchedAt == null
                || android.os.SystemClock.elapsedRealtime() - fetchedAt > 1000) {
            m3u8ContentCache.remove(url);
            m3u8FetchedAt.remove(url);
            return null;
        }
        return m3u8ContentCache.get(url);
    }

    private void cacheM3u8Content(String url, String content) {
        m3u8ContentCache.put(url, content);
        m3u8FetchedAt.put(url, android.os.SystemClock.elapsedRealtime());
    }

    private boolean isM3u8Url(String url) {
        if (url == null || url.isEmpty()) return false;
        try {
            // Uri.getPath() excludes query strings and fragments, which commonly
            // appear on signed HLS playlist URLs.
            String path = Uri.parse(url).getPath();
            return path != null && path.toLowerCase(java.util.Locale.ROOT).endsWith(".m3u8");
        } catch (Exception ignored) {
            return false;
        }
    }

    private JSONObject jsonData(String key, String value) {
        JSONObject data = new JSONObject();
        try { data.put(key, value); } catch (Exception ignored) { }
        return data;
    }

    // Keep untrusted remote playlists bounded before caching or sending them
    // through the room WebSocket. A playlist larger than 8 MiB is rejected.
    private String readPlaylistBody(okhttp3.ResponseBody body) throws IOException {
        final int maxBytes = 8 * 1024 * 1024;
        long declaredLength = body.contentLength();
        if (declaredLength > maxBytes) {
            throw new IOException("HLS 播放列表超过 8 MiB，已拒绝读取");
        }
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        java.io.InputStream input = body.byteStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            total += count;
            if (total > maxBytes) {
                throw new IOException("HLS 播放列表超过 8 MiB，已停止读取");
            }
            output.write(buffer, 0, count);
        }
        return output.toString("UTF-8");
    }

    // VideoTogether's official relay messages ask the room host to return playlist
    // text or the absolute URL of a playlist entry. This is not a media-byte proxy.
    private void fetchAndReplyM3u8(String m3u8Url) {
        if (m3u8Url == null || m3u8Url.isEmpty()) return;
        final int requestGeneration = socketGeneration;
        final WebSocket requestSocket = socket;
        if (requestSocket == null || !"master".equals(role) || leavingRoom) return;
        new Thread(() -> {
            try {
                String content = getFreshM3u8Content(m3u8Url);
                if (content == null) {
                    Request request = new Request.Builder().url(m3u8Url)
                            .header("User-Agent", "VideoTogether-Android/1.0").build();
                    try (Response response = http.newCall(request).execute()) {
                        if (!response.isSuccessful() || response.body() == null) {
                            throw new IllegalStateException("HTTP " + response.code());
                        }
                        content = readPlaylistBody(response.body());
                    }
                }
                // A playlist fetch may outlive the room. Never cache or relay its
                // result after leaving, reconnecting, or joining another room.
                if (requestGeneration != socketGeneration || socket != requestSocket
                        || leavingRoom || !"master".equals(role)) return;
                cacheM3u8Content(m3u8Url, content);
                JSONObject data = new JSONObject();
                data.put("m3u8Url", m3u8Url);
                data.put("content", content);
                JSONObject message = new JSONObject();
                message.put("method", "m3u8_resp");
                message.put("data", data);
                requestSocket.send(message.toString());
            } catch (Exception e) {
                if (requestGeneration == socketGeneration && socket == requestSocket
                        && !leavingRoom && "master".equals(role)) {
                    runOnUiThread(() -> status.setText("HLS 列表中继失败：" + e.getMessage()));
                }
            }
        }).start();
    }

    private void fetchAndReplyRealUrl(String m3u8Url, int index, String origin) {
        if (m3u8Url == null || m3u8Url.isEmpty() || index < 0 || origin == null || origin.isEmpty()) return;
        final int requestGeneration = socketGeneration;
        final WebSocket requestSocket = socket;
        if (requestSocket == null || !"master".equals(role) || leavingRoom) return;
        new Thread(() -> {
            try {
                String content = getFreshM3u8Content(m3u8Url);
                if (content == null) {
                    Request request = new Request.Builder().url(m3u8Url)
                            .header("User-Agent", "VideoTogether-Android/1.0").build();
                    try (Response response = http.newCall(request).execute()) {
                        if (!response.isSuccessful() || response.body() == null) {
                            throw new IllegalStateException("HTTP " + response.code());
                        }
                        content = readPlaylistBody(response.body());
                    }
                }
                int current = 0;
                String resolved = null;
                for (String raw : content.split("\\r?\\n")) {
                    String line = raw.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    if (current++ == index) {
                        resolved = URI.create(m3u8Url).resolve(line).toString();
                        break;
                    }
                }
                if (resolved == null) throw new IllegalStateException("播放列表中没有对应分片");
                if (requestGeneration != socketGeneration || socket != requestSocket
                        || leavingRoom || !"master".equals(role)) return;
                cacheM3u8Content(m3u8Url, content);
                realUrlCache.put(origin, resolved);
                JSONObject data = new JSONObject();
                data.put("origin", origin);
                data.put("real", resolved);
                JSONObject message = new JSONObject();
                message.put("method", "url_resp");
                message.put("data", data);
                requestSocket.send(message.toString());
            } catch (Exception e) {
                if (requestGeneration == socketGeneration && socket == requestSocket
                        && !leavingRoom && "master".equals(role)) {
                    runOnUiThread(() -> status.setText("HLS 分片地址中继失败：" + e.getMessage()));
                }
            }
        }).start();
    }

    private void clearRoomRelayState() {
        lastRequestedM3u8Url = "";
        m3u8ContentCache.clear();
        m3u8FetchedAt.clear();
        realUrlCache.clear();
        // Wake any player threads waiting for a host playlist immediately.
        for (CountDownLatch pending : pendingPlaylistRequests.values()) pending.countDown();
        pendingPlaylistRequests.clear();
    }

    private void exitRoom() {
        leavingRoom = true;
        socketGeneration++;
        if (reconnectTask != null) handler.removeCallbacks(reconnectTask);
        reconnectTask = null;
        role = "";
        roomName = "";
        roomPassword = "";
        clearRoomRelayState();
        handler.removeCallbacks(roomHeartbeat);
        handler.removeCallbacks(memberHeartbeat);
        memberRoomUrl = "";
        if (socket != null) {
            socket.close(1000, "leave room");
            socket = null;
        }
        status.setText("已退出房间。");
    }

    @Override protected void onStop() {
        super.onStop();
        if (player != null) player.pause();
    }

    @Override protected void onDestroy() {
        leavingRoom = true;
        socketGeneration++;
        if (reconnectTask != null) handler.removeCallbacks(reconnectTask);
        handler.removeCallbacks(roomHeartbeat);
        handler.removeCallbacks(memberHeartbeat);
        if (socket != null) socket.close(1000, "activity destroyed");
        if (player != null) { player.release(); player = null; }
        if (videoCache != null) { videoCache.release(); videoCache = null; }
        if (http != null) http.dispatcher().executorService().shutdown();
        super.onDestroy();
    }
}
