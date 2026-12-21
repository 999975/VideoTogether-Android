package org.videotogether.android;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.net.Uri;
import android.net.ConnectivityManager;
import android.net.Network;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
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
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import org.json.JSONObject;

import java.io.File;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.net.URI;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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
    private String tempUser = "";
    private ExoPlayer player;
    private SimpleCache videoCache;
    private PlayerView playerView;
    private FrameLayout playerContainer;
    private Button touchLockButton;
    private TextView fullscreenAspectButton;
    private FixedRatioFrameLayout videoViewport;
    private int videoResizeMode = 0;
    private boolean touchLocked = false;
    private boolean playerControllerVisible = true;
    private LinearLayout root, controls;
    private ScrollView controlsScroll;
    private boolean fullscreen = false;
    private EditText urlInput, roomInput, passwordInput;
    private Button retryButton;
    private int playbackRetryAttempts = 0;
    private Runnable playbackRetryTask;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    // Keep default-network handover decisions in a pure Java state helper.
    private final PlaybackNetworkState playbackNetworkState = new PlaybackNetworkState();
    private TextView status, cacheInfo, roomInfo, fullscreenRoomInfo, fullscreenSyncInfo, fullscreenNetworkSpeed, playbackInfo;
    private final ArrayDeque<String> hlsDiagnosticEntries = new ArrayDeque<>();
    private static final int MAX_HLS_DIAGNOSTIC_ENTRIES = 300;
    private final AtomicLong cacheHitBytes = new AtomicLong();
    private final AtomicLong networkBytesTotal = new AtomicLong();
    private final AtomicLong networkManifestBytes = new AtomicLong();
    private final AtomicLong networkMediaBytes = new AtomicLong();
    private final AtomicLong networkOtherBytes = new AtomicLong();
    // Cache index scans can be expensive on large HLS sessions; keep them off the UI thread.
    private final ExecutorService cacheDiagnosticsExecutor =
            Executors.newSingleThreadExecutor();
    private final AtomicBoolean cacheDiagnosticsRunning = new AtomicBoolean(false);
    private final AtomicBoolean activityDestroyed = new AtomicBoolean(false);
    private final Runnable cacheDiagnosticsUpdater = new Runnable() {
        @Override public void run() {
            // Do not let an in-flight refresh reschedule itself after Activity teardown.
            if (isFinishing() || isDestroyed()) return;
            if (cacheInfo != null && cacheDiagnosticsRunning.compareAndSet(false, true)) {
                final SimpleCache cache = videoCache;
                try {
                    cacheDiagnosticsExecutor.execute(() -> {
                        long occupied = 0;
                        int cachedResources = 0;
                        int cachedSpans = 0;
                        int mediaResources = 0;
                        try {
                            if (cache != null) {
                                occupied = cache.getCacheSpace();
                                for (String key : cache.getKeys()) {
                                    // Stop an expensive index walk promptly when the Activity is closing.
                                    if (activityDestroyed.get()) break;
                                    int spanCount = cache.getCachedSpans(key).size();
                                    if (spanCount <= 0) continue;
                                    cachedResources++;
                                    cachedSpans += spanCount;
                                    String resourcePath = Uri.parse(key).getPath();
                                    if (resourcePath != null) {
                                        String lowerPath = resourcePath.toLowerCase(java.util.Locale.US);
                                        if (lowerPath.endsWith(".ts") || lowerPath.endsWith(".m4s")
                                                || lowerPath.endsWith(".aac") || lowerPath.endsWith(".mp4")) {
                                            mediaResources++;
                                        }
                                    }
                                }
                            }
                        } catch (Exception e) {
                            android.util.Log.w("VideoTogether", "Unable to inspect cache contents", e);
                        }
                        final long occupiedBytes = occupied;
                        final int resources = cachedResources;
                        final int spans = cachedSpans;
                        final int media = mediaResources;
                        final long hits = cacheHitBytes.get();
                        final long network = networkBytesTotal.get();
                        final long manifestNetwork = networkManifestBytes.get();
                        final long mediaNetwork = networkMediaBytes.get();
                        final long otherNetwork = networkOtherBytes.get();
                        final double hitRate = hits + network > 0
                                ? hits * 100.0 / (hits + network) : 0.0;
                        handler.post(() -> {
                            if (cacheInfo != null && !isFinishing() && !isDestroyed()) {
                                cacheInfo.setText(String.format(java.util.Locale.US,
                                        "磁盘缓存：%.1f / 200 MB  ·  累计命中：%.1f MB\n缓存命中率：%.1f%%  ·  网络读取：%.1f MB\n网络分类：清单 %.1f / 媒体 %.1f / 其他 %.1f MB\n缓存资源：%d  ·  媒体资源：%d  ·  缓存块：%d",
                                        occupiedBytes / 1048576.0, hits / 1048576.0,
                                        hitRate, network / 1048576.0,
                                        manifestNetwork / 1048576.0, mediaNetwork / 1048576.0,
                                        otherNetwork / 1048576.0,
                                        resources, media, spans));
                            }
                        });
                        cacheDiagnosticsRunning.set(false);
                    });
                } catch (RejectedExecutionException rejected) {
                    cacheDiagnosticsRunning.set(false);
                }
            }
            // A full SimpleCache index walk is diagnostic-only; avoid doing it too often.
            if (!activityDestroyed.get() && !isFinishing() && !isDestroyed()) {
                handler.postDelayed(this, 5000L);
            }
        }
    };
    private int videoWidth = 0, videoHeight = 0, videoBitrate = -1;
    private float videoFrameRate = -1f;
    private final AtomicLong networkBytesWindow = new AtomicLong();
    private final Runnable networkSpeedUpdater = new Runnable() {
        private long lastSampleMs = android.os.SystemClock.elapsedRealtime();
        @Override public void run() {
            long now = android.os.SystemClock.elapsedRealtime();
            long elapsed = Math.max(1, now - lastSampleMs);
            long bytes = networkBytesWindow.getAndSet(0);
            lastSampleMs = now;
            double bytesPerSecond = bytes * 1000.0 / elapsed;
            String value = bytesPerSecond >= 1024 * 1024
                    ? String.format(java.util.Locale.US, "%.2f MB/s", bytesPerSecond / (1024 * 1024))
                    : String.format(java.util.Locale.US, "%.0f KB/s", bytesPerSecond / 1024.0);
            String display = "实时网速  ↓ " + value;
            if (fullscreenNetworkSpeed != null) fullscreenNetworkSpeed.setText(display);
            handler.postDelayed(this, 1000);
        }
    };
    private OkHttpClient http;
    private volatile WebSocket socket;
    private volatile String role = "";
    private volatile int socketGeneration = 0;
    private int reconnectAttempts = 0;
    private volatile boolean leavingRoom = false;
    private Runnable reconnectTask;
    private String roomName = "", roomPassword = "";
    // Keep the same VideoTogether identity across process restarts so an existing room\n    // continues to recognize this device as its original host.\n    private String tempUser = "";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean applyingRemote = false;
    private final ConcurrentHashMap<String, String> m3u8ContentCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> m3u8BaseUrlCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> m3u8FetchedAt = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> realUrlCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CountDownLatch> pendingPlaylistRequests = new ConcurrentHashMap<>();
    // Bound concurrent host-side HLS playlist fetches to avoid one thread per request.
    private final Semaphore relayFetchPermits = new Semaphore(4);
    // Track active host-side HLS HTTP calls so room changes can cancel them immediately.
    private final ConcurrentHashMap<okhttp3.Call, Boolean> activeRelayCalls = new ConcurrentHashMap<>();
    // Avoid duplicate host fetches for identical playlist and segment-URL requests.
    private final ConcurrentHashMap<String, Boolean> activeRelayRequests = new ConcurrentHashMap<>();
    // Let segment URL resolution reuse a playlist fetch already in progress.
    private final ConcurrentHashMap<String, CountDownLatch> activePlaylistFetches = new ConcurrentHashMap<>();
    private String lastRequestedM3u8Url = "";
    // Require a stable host media URL before replacing a member's current item.
    private final RoomMediaSourceGate memberMediaSourceGate = new RoomMediaSourceGate();
    // Server Unix time anchored to Android's monotonic clock at calibration.
    private volatile double serverClockAnchorServerSeconds = 0;
    private volatile long serverClockAnchorElapsedMs = 0;
    private volatile boolean serverClockSynced = false;
    // Diagnostic marker for the most recent room-driven member seek. This does not
    // affect playback; it lets Player.Listener correlate the resulting discontinuity.
    private long pendingRoomSyncSeekTargetMs = -1;
    private long pendingRoomSyncSeekElapsedMs = 0;
    // Latest host update timestamp and monotonic send time for the server's four-timestamp reply.
    private volatile double lastRoomUpdateSendLocalTimestamp = 0;
    private volatile long lastRoomUpdateSendElapsedMs = 0;

    private final Runnable roomHeartbeat = new Runnable() {
        @Override public void run() {
            if (!"master".equals(role) || socket == null || leavingRoom) return;
            sendRoomState(socketGeneration);
            handler.postDelayed(this, 1000);
        }
    };

    private volatile String memberRoomUrl = "";
    // An explicit room join must apply its first valid snapshot even when the
    // player still holds media from the room that was previously left.
    private boolean initialMemberRoomSnapshotPending = false;
    private final Runnable memberHeartbeat = new Runnable() {
        @Override public void run() {
            if (!"member".equals(role) || socket == null || leavingRoom) return;
            sendMemberStatus(socketGeneration);
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        loadOrCreateTempUser();
        // Keep the display awake while this Activity is in the foreground.
        // Android automatically restores the user's normal screen timeout when the app is not visible.
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // Keep the Activity window and its content at the full available size.
        // Use white for the app background; keep the video surface itself black.
        getWindow().setBackgroundDrawableResource(android.R.color.white);
        getWindow().setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        getWindow().getDecorView().setBackgroundColor(Color.WHITE);
        configureEdgeToEdgeWindow(false);

        root = new LinearLayout(this);
        if (android.os.Build.VERSION.SDK_INT >= 20) {
            final int baseLeft = root.getPaddingLeft();
            final int baseTop = root.getPaddingTop();
            final int baseRight = root.getPaddingRight();
            final int baseBottom = root.getPaddingBottom();
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                // Immersive playback must use every pixel; normal layouts keep
                // interactive controls clear of status/navigation bars and cutouts.
                if (fullscreen) {
                    view.setPadding(baseLeft, baseTop, baseRight, baseBottom);
                } else {
                    // System-bar insets alone are not sufficient on every device:
                    // explicitly include display-cutout safe insets on Android 9+.
                    int safeLeft = insets.getSystemWindowInsetLeft();
                    int safeTop = insets.getSystemWindowInsetTop();
                    int safeRight = insets.getSystemWindowInsetRight();
                    int safeBottom = insets.getSystemWindowInsetBottom();

                    if (android.os.Build.VERSION.SDK_INT >= 28) {
                        android.view.DisplayCutout cutout = insets.getDisplayCutout();
                        if (cutout != null) {
                            safeLeft = Math.max(safeLeft, cutout.getSafeInsetLeft());
                            safeTop = Math.max(safeTop, cutout.getSafeInsetTop());
                            safeRight = Math.max(safeRight, cutout.getSafeInsetRight());
                            safeBottom = Math.max(safeBottom, cutout.getSafeInsetBottom());
                        }
                    }

                    // Android 12+ also exposes rounded-corner radii. Keep edge
                    // controls inside those corners without reducing immersive video.
                    if (android.os.Build.VERSION.SDK_INT >= 31) {
                        android.view.RoundedCorner corner;
                        corner = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT);
                        if (corner != null) safeLeft = Math.max(safeLeft, corner.getRadius());
                        corner = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_LEFT);
                        if (corner != null) safeLeft = Math.max(safeLeft, corner.getRadius());
                        corner = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_RIGHT);
                        if (corner != null) safeRight = Math.max(safeRight, corner.getRadius());
                        corner = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_RIGHT);
                        if (corner != null) safeRight = Math.max(safeRight, corner.getRadius());
                        corner = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT);
                        if (corner != null) safeTop = Math.max(safeTop, corner.getRadius());
                        corner = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_RIGHT);
                        if (corner != null) safeTop = Math.max(safeTop, corner.getRadius());
                        corner = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_LEFT);
                        if (corner != null) safeBottom = Math.max(safeBottom, corner.getRadius());
                        corner = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_RIGHT);
                        if (corner != null) safeBottom = Math.max(safeBottom, corner.getRadius());
                    }

                    view.setPadding(
                            baseLeft + safeLeft,
                            baseTop + safeTop,
                            baseRight + safeRight,
                            baseBottom + safeBottom);
                }
                return insets;
            });
        }
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(0, 0, 0, 0);

        controlsScroll = new ScrollView(this);
        controlsScroll.setFillViewport(false);
        controlsScroll.setVerticalScrollBarEnabled(true);

        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controlsScroll.addView(controls, new ScrollView.LayoutParams(-1, -2));

        TextView title = new TextView(this);
        title.setText("VideoTogether Android");
        title.setTextSize(22);
        title.setGravity(Gravity.CENTER);
        controls.addView(title, new LinearLayout.LayoutParams(-1, -2));
        TextView subtitle = new TextView(this);
        subtitle.setText("在线视频播放 · HLS 支持 · 房间同步");
        subtitle.setTag("portrait-subtitle");
        subtitle.setTextSize(12);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setPadding(0, 0, 0, dp(8));
        controls.addView(subtitle, new LinearLayout.LayoutParams(-1, -2));

        addPortraitSectionTitle("视频播放");
        urlInput = new EditText(this);
        urlInput.setSingleLine(true);
        urlInput.setHint("视频直链：MP4 / m3u8");
        controls.addView(urlInput, new LinearLayout.LayoutParams(-1, -2));
        String lastUrl = getPreferences(MODE_PRIVATE).getString("last_video_url", "");
        if (!lastUrl.isEmpty()) urlInput.setText(lastUrl);

        Button play = new Button(this);
        play.setText("播放视频");
        controls.addView(play, new LinearLayout.LayoutParams(-1, -2));
        retryButton = new Button(this);
        retryButton.setText("重新加载视频");
        retryButton.setVisibility(View.GONE);
        controls.addView(retryButton, new LinearLayout.LayoutParams(-1, -2));

        addPortraitSectionTitle("同步房间");
        roomInput = new EditText(this);
        roomInput.setSingleLine(true);
        roomInput.setHint("房间名称");
        controls.addView(roomInput, new LinearLayout.LayoutParams(-1, -2));

        passwordInput = new EditText(this);
        passwordInput.setSingleLine(true);
        passwordInput.setHint("房间密码（可留空）");
        controls.addView(passwordInput, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout roomButtons = new LinearLayout(this);
        roomButtons.setOrientation(LinearLayout.HORIZONTAL);
        Button create = new Button(this);
        create.setText("创建房间");
        Button join = new Button(this);
        join.setText("加入房间");
        Button exit = new Button(this);
        exit.setText("退出");
        roomButtons.addView(create, new LinearLayout.LayoutParams(0, -2, 1));
        roomButtons.addView(join, new LinearLayout.LayoutParams(0, -2, 1));
        roomButtons.addView(exit, new LinearLayout.LayoutParams(0, -2, 1));
        controls.addView(roomButtons, new LinearLayout.LayoutParams(-1, -2));

        playerView = new PlayerView(this);
        playerView.setBackgroundColor(Color.BLACK);
        playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        playerView.setControllerVisibilityListener((PlayerView.ControllerVisibilityListener) (visibility) -> {
            playerControllerVisible = visibility == View.VISIBLE;
            updateFullscreenNetworkSpeedVisibility();
            updateFullscreenRoomInfoVisibility();
            updatePlaybackInfoVisibility();
            updateFullscreenAspectButtonVisibility();
            if (!touchLocked) updateTouchLockButtonVisibility();
        });

        // The lock and display controls sit above the video surface.
        playerContainer = new FrameLayout(this);
        playerContainer.setBackgroundColor(Color.BLACK);
        videoViewport = new FixedRatioFrameLayout();
        videoViewport.setBackgroundColor(Color.BLACK);
        videoViewport.addView(playerView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        playerContainer.addView(videoViewport, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));

        fullscreenNetworkSpeed = new TextView(this);
        fullscreenNetworkSpeed.setText("实时网速  ↓ 0 KB/s");
        fullscreenNetworkSpeed.setTextColor(Color.WHITE);
        fullscreenNetworkSpeed.setTextSize(13);
        fullscreenNetworkSpeed.setTypeface(null, android.graphics.Typeface.BOLD);
        fullscreenNetworkSpeed.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable speedBackground = new GradientDrawable();
        speedBackground.setColor(0x99000000);
        speedBackground.setCornerRadius(dp(18));
        fullscreenNetworkSpeed.setBackground(speedBackground);
        fullscreenNetworkSpeed.setClickable(false);
        FrameLayout.LayoutParams speedParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        speedParams.setMargins(0, dp(14), dp(14), 0);
        playerContainer.addView(fullscreenNetworkSpeed, speedParams);
        fullscreenNetworkSpeed.setVisibility(View.GONE);

        fullscreenRoomInfo = new TextView(this);
        fullscreenRoomInfo.setTextColor(Color.WHITE);
        fullscreenRoomInfo.setTextSize(13);
        fullscreenRoomInfo.setTypeface(null, android.graphics.Typeface.BOLD);
        fullscreenRoomInfo.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable roomOverlayBackground = new GradientDrawable();
        roomOverlayBackground.setColor(0x99000000);
        roomOverlayBackground.setCornerRadius(dp(12));
        fullscreenRoomInfo.setBackground(roomOverlayBackground);
        fullscreenRoomInfo.setClickable(false);
        // Room/member details are stacked above the sync confirmation on the right.
        fullscreenRoomInfo.setVisibility(View.GONE);

        fullscreenSyncInfo = new TextView(this);
        fullscreenSyncInfo.setTextColor(Color.WHITE);
        fullscreenSyncInfo.setTextSize(12);
        fullscreenSyncInfo.setTypeface(null, android.graphics.Typeface.BOLD);
        fullscreenSyncInfo.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable syncOverlayBackground = new GradientDrawable();
        syncOverlayBackground.setColor(0x99000000);
        syncOverlayBackground.setCornerRadius(dp(12));
        fullscreenSyncInfo.setBackground(syncOverlayBackground);
        fullscreenSyncInfo.setClickable(false);
        fullscreenSyncInfo.setVisibility(View.GONE);

        LinearLayout fullscreenRoomStatusStack = new LinearLayout(this);
        fullscreenRoomStatusStack.setOrientation(LinearLayout.VERTICAL);
        fullscreenRoomStatusStack.setGravity(Gravity.END);
        fullscreenRoomStatusStack.addView(fullscreenRoomInfo,
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams syncStackParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        syncStackParams.topMargin = dp(8);
        fullscreenRoomStatusStack.addView(fullscreenSyncInfo, syncStackParams);
        FrameLayout.LayoutParams roomStatusStackParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL | Gravity.END);
        roomStatusStackParams.setMargins(0, 0, dp(14), 0);
        playerContainer.addView(fullscreenRoomStatusStack, roomStatusStackParams);

        playbackInfo = new TextView(this);
        playbackInfo.setText("分辨率 --  ·  码率 --  ·  帧率 --");
        playbackInfo.setTextColor(Color.WHITE);
        playbackInfo.setTextSize(12);
        playbackInfo.setTypeface(null, android.graphics.Typeface.BOLD);
        playbackInfo.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable infoBackground = new GradientDrawable();
        infoBackground.setColor(0x99000000);
        infoBackground.setCornerRadius(dp(12));
        playbackInfo.setBackground(infoBackground);
        playbackInfo.setClickable(false);
        FrameLayout.LayoutParams infoParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        // Place codec details directly beneath the fullscreen network-speed indicator.
        infoParams.setMargins(0, dp(60), dp(14), 0);
        playerContainer.addView(playbackInfo, infoParams);
        playbackInfo.setVisibility(View.GONE);

        fullscreenAspectButton = new TextView(this);
        fullscreenAspectButton.setTextColor(Color.WHITE);
        fullscreenAspectButton.setTextSize(14);
        fullscreenAspectButton.setTypeface(null, android.graphics.Typeface.BOLD);
        fullscreenAspectButton.setGravity(Gravity.CENTER);
        fullscreenAspectButton.setPadding(dp(14), dp(9), dp(14), dp(9));
        GradientDrawable aspectBackground = new GradientDrawable();
        aspectBackground.setColor(0x99000000);
        aspectBackground.setCornerRadius(dp(18));
        fullscreenAspectButton.setBackground(aspectBackground);
        fullscreenAspectButton.setText("画面：原始比例 ▾");
        FrameLayout.LayoutParams aspectParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        aspectParams.setMargins(dp(14), dp(14), 0, 0);
        playerContainer.addView(fullscreenAspectButton, aspectParams);
        fullscreenAspectButton.setOnClickListener(v -> showVideoResizeMenu());
        fullscreenAspectButton.setVisibility(View.GONE);

        touchLockButton = new Button(this);
        touchLockButton.setText("🔒︎");
        touchLockButton.setTextColor(Color.BLACK);
        touchLockButton.setBackgroundColor(Color.TRANSPARENT);
        touchLockButton.setTextSize(22);
        touchLockButton.setAllCaps(false);
        touchLockButton.setMinWidth(dp(48));
        touchLockButton.setMinHeight(dp(48));
        touchLockButton.setPadding(dp(8), dp(4), dp(8), dp(4));
        FrameLayout.LayoutParams lockParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL | Gravity.START);
        // Place the lock icon at the vertical center of the player's left edge.
        lockParams.setMargins(dp(8), 0, 0, 0);
        playerContainer.addView(touchLockButton, lockParams);
        touchLockButton.setVisibility(View.GONE);
        touchLockButton.setOnClickListener(v -> {
            if (touchLocked) {
                setTouchLocked(false);
            } else {
                setTouchLocked(true);
            }
        });
        playerView.setOnClickListener(v -> {
            if (touchLocked) showTouchLockButtonTemporarily();
        });

        status = new TextView(this);
        status.setText("播放缓存上限 200 MB。支持直接视频链接；房间同步正在连接时显示状态。");
        status.setTextSize(13);
        controls.addView(status, new LinearLayout.LayoutParams(-1, -2));
        cacheInfo = new TextView(this);
        cacheInfo.setText("磁盘缓存：读取中…");
        cacheInfo.setTextSize(12);
        cacheInfo.setTextColor(0xFF666666);
        controls.addView(cacheInfo, new LinearLayout.LayoutParams(-1, -2));

        Button copyDiagnostics = new Button(this);
        copyDiagnostics.setText("复制同步诊断日志");
        controls.addView(copyDiagnostics, new LinearLayout.LayoutParams(-1, -2));
        copyDiagnostics.setOnClickListener(v -> copyHlsDiagnostics());

        setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        applyResponsiveLayout();
        loadRoomCredentials();
        getSharedPreferences("relay_secure", MODE_PRIVATE).edit().clear().apply();

        initializePlayer();
        registerPlaybackNetworkCallback();
        handler.postDelayed(networkSpeedUpdater, 1000);
        handler.post(cacheDiagnosticsUpdater);
        http = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .build();

        play.setOnClickListener(v -> startVideo());
        retryButton.setOnClickListener(v -> startVideo());
        // Keep player-surface taps separate from room action buttons.
        create.setOnClickListener(v -> createRoom());
        join.setOnClickListener(v -> joinRoom());
        exit.setOnClickListener(v -> exitRoom());
    }


    private void registerPlaybackNetworkCallback() {
        if (android.os.Build.VERSION.SDK_INT < 24) return;
        connectivityManager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (connectivityManager == null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onLost(Network network) {
                handler.post(() -> {
                    // Ignore delayed loss notifications for an old default network.
                    if (!playbackNetworkState.onLost(network)) return;
                    if (status != null) status.setText("网络连接已断开，等待网络恢复…");
                });
            }

            @Override public void onAvailable(Network network) {
                handler.post(() -> {
                    boolean wasWaitingForNetwork = playbackNetworkState.onAvailable(network);
                    if (wasWaitingForNetwork && status != null) {
                        status.setText("网络已连接，正在确认互联网可用性…");
                    }
                });
            }

            @Override public void onCapabilitiesChanged(
                    Network network, android.net.NetworkCapabilities capabilities) {
                if (capabilities == null
                        || !capabilities.hasCapability(
                                android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    return;
                }
                handler.post(() -> {
                    // Only the validated current default network may resume playback.
                    if (!playbackNetworkState.onValidated(network)) return;
                    // onAvailable() can precede actual internet access. Resume the
                    // pending retry only after Android validates this network.
                    if (playbackRetryTask != null && player != null
                            && player.getCurrentMediaItem() != null) {
                        handler.removeCallbacks(playbackRetryTask);
                        Runnable pendingRetry = playbackRetryTask;
                        playbackRetryTask = null;
                        pendingRetry.run();
                    } else if (status != null && retryButton != null
                            && retryButton.getVisibility() == View.VISIBLE) {
                        status.setText("互联网连接已恢复；可点击“重新加载视频”继续播放。");
                    }
                });
            }
        };
        try {
            connectivityManager.registerDefaultNetworkCallback(networkCallback);
        } catch (Exception e) {
            networkCallback = null;
            android.util.Log.w("VideoTogether", "Unable to register network callback", e);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void addPortraitSectionTitle(String value) {
        TextView heading = new TextView(this);
        heading.setText(value);
        heading.setTag("portrait-section");
        heading.setTextSize(14);
        heading.setTypeface(null, android.graphics.Typeface.BOLD);
        heading.setPadding(dp(2), dp(13), dp(2), dp(7));
        controls.addView(heading, new LinearLayout.LayoutParams(-1, -2));
    }

    // A centered 16:9 viewport used only when the user selects that mode.
    private final class FixedRatioFrameLayout extends FrameLayout {
        private boolean fixedRatioEnabled = false;

        FixedRatioFrameLayout() { super(MainActivity.this); }

        void setFixedRatioEnabled(boolean enabled) {
            if (fixedRatioEnabled != enabled) {
                fixedRatioEnabled = enabled;
                requestLayout();
            }
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int height = MeasureSpec.getSize(heightMeasureSpec);
            int contentWidth = width;
            int contentHeight = height;
            if (fixedRatioEnabled && width > 0 && height > 0) {
                contentHeight = Math.round(width * 9f / 16f);
                if (contentHeight > height) {
                    contentHeight = height;
                    contentWidth = Math.round(height * 16f / 9f);
                }
            }
            setMeasuredDimension(contentWidth, contentHeight);
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                child.measure(
                        MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(contentHeight, MeasureSpec.EXACTLY));
            }
        }

        @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                child.layout(0, 0, right - left, bottom - top);
            }
        }
    }

    private void setVideoResizeMode(int mode) {
        videoResizeMode = Math.max(0, Math.min(3, mode));
        getPreferences(MODE_PRIVATE).edit().putInt("video_resize_mode", videoResizeMode).apply();
        applyVideoResizeMode(fullscreen ? videoResizeMode : 0);
        updateFullscreenAspectButtonLabel();
    }

    private void applyVideoResizeMode(int mode) {
        if (videoViewport != null) videoViewport.setFixedRatioEnabled(mode == 1);
        if (playerView != null) {
            int resize = AspectRatioFrameLayout.RESIZE_MODE_FIT;
            if (mode == 2) resize = AspectRatioFrameLayout.RESIZE_MODE_FILL;
            else if (mode == 3) resize = AspectRatioFrameLayout.RESIZE_MODE_ZOOM;
            playerView.setResizeMode(resize);
        }
    }

    private void updateFullscreenAspectButtonLabel() {
        if (fullscreenAspectButton == null) return;
        String[] labels = {"原始比例", "16:9", "拉伸填充", "裁剪铺满"};
        fullscreenAspectButton.setText("画面：" + labels[videoResizeMode] + " ▾");
    }

    private void showVideoResizeMenu() {
        if (fullscreenAspectButton == null) return;
        PopupMenu menu = new PopupMenu(this, fullscreenAspectButton);
        String[] labels = {"原始比例", "16:9", "拉伸填充", "裁剪铺满"};
        for (int i = 0; i < labels.length; i++) menu.getMenu().add(0, i, i, labels[i]);
        menu.setOnMenuItemClickListener(item -> {
            setVideoResizeMode(item.getItemId());
            return true;
        });
        menu.show();
    }

    // Draw behind transparent system bars on phones with notches and gesture
    // navigation, while applying safe insets to the app's content container.
    private void configureEdgeToEdgeWindow(boolean immersive) {
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            getWindow().setStatusBarColor(Color.TRANSPARENT);
            getWindow().setNavigationBarColor(Color.TRANSPARENT);
        }

        // Android 9+ normally keeps app content out of display-cutout areas.
        // Explicitly allow immersive video to draw behind the punch-hole/notch;
        // restore the platform default when leaving fullscreen.
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            android.view.WindowManager.LayoutParams windowParams = getWindow().getAttributes();
            if (immersive) {
                windowParams.layoutInDisplayCutoutMode =
                        android.os.Build.VERSION.SDK_INT >= 30
                                ? android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                                : android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            } else {
                windowParams.layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
            }
            getWindow().setAttributes(windowParams);
        }
        int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (android.os.Build.VERSION.SDK_INT >= 23) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (android.os.Build.VERSION.SDK_INT >= 26) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        if (immersive) {
            flags |= View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        }
        getWindow().getDecorView().setSystemUiVisibility(flags);
    }

    // The home screen is a control/settings page only. The Media3 player
    // surface is attached to the window exclusively while immersive playback
    // is active, so no empty or embedded player remains on the home screen.
    private void applyResponsiveLayout() {
        if (root == null || controlsScroll == null || playerView == null || playerContainer == null) return;
        root.removeAllViews();

        if (fullscreen) {
            stylePortraitControls(false);
            root.setOrientation(LinearLayout.VERTICAL);
            controlsScroll.setVisibility(View.GONE);
            applyVideoResizeMode(videoResizeMode);
            updateTouchLockButtonVisibility();
            root.addView(playerContainer, new LinearLayout.LayoutParams(-1, -1));
            return;
        }

        controlsScroll.setVisibility(View.VISIBLE);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(controlsScroll, new LinearLayout.LayoutParams(-1, -1));
        int orientation = getResources().getConfiguration().orientation;
        stylePortraitControls(orientation != Configuration.ORIENTATION_LANDSCAPE);
        // Keep the player configured for its native fit mode while detached;
        // startVideo() enters fullscreen and reattaches the same PlayerView.
        applyVideoResizeMode(0);
        updateTouchLockButtonVisibility();
        updateFullscreenAspectButtonVisibility();
    }

    // Visual-only styling for the portrait control panel. The player surface,
    // fullscreen path and landscape layout are deliberately left untouched.
    private void stylePortraitControls(boolean enabled) {
        if (controls == null) return;
        final int ink = Color.rgb(28, 39, 57);
        final int muted = Color.rgb(99, 112, 132);
        final int line = Color.rgb(225, 231, 240);
        final int blue = Color.rgb(38, 103, 224);
        controls.setPadding(enabled ? dp(18) : 0, enabled ? dp(18) : 0,
                enabled ? dp(18) : 0, enabled ? dp(22) : 0);
        controls.setBackgroundColor(enabled ? Color.rgb(244, 247, 252) : Color.WHITE);
        if (controlsScroll != null) {
            controlsScroll.setBackgroundColor(enabled ? Color.rgb(244, 247, 252) : Color.WHITE);
            controlsScroll.setClipToPadding(false);
        }

        for (int i = 0; i < controls.getChildCount(); i++) {
            View child = controls.getChildAt(i);
            if (child instanceof EditText) {
                EditText field = (EditText) child;
                if (enabled) {
                    GradientDrawable bg = new GradientDrawable();
                    bg.setColor(Color.WHITE);
                    bg.setCornerRadius(dp(14));
                    bg.setStroke(dp(1), line);
                    field.setBackground(bg);
                    field.setPadding(dp(15), dp(13), dp(15), dp(13));
                    field.setTextColor(ink);
                    field.setHintTextColor(Color.rgb(148, 158, 174));
                    field.setTextSize(15);
                    field.setMinHeight(dp(50));
                    field.setElevation(dp(1));
                } else {
                    field.setBackgroundResource(android.R.drawable.edit_text);
                    field.setTextSize(18);
                    field.setMinHeight(0);
                    field.setElevation(0);
                }
            } else if (child instanceof Button) {
                Button button = (Button) child;
                if (enabled) {
                    boolean primary = "播放视频".contentEquals(button.getText());
                    GradientDrawable bg = new GradientDrawable(
                            primary ? GradientDrawable.Orientation.LEFT_RIGHT : GradientDrawable.Orientation.TOP_BOTTOM,
                            primary ? new int[]{Color.rgb(43, 119, 239), Color.rgb(35, 91, 207)}
                                    : new int[]{Color.WHITE, Color.rgb(250, 251, 254)});
                    bg.setCornerRadius(dp(14));
                    if (!primary) bg.setStroke(dp(1), line);
                    button.setBackground(bg);
                    button.setTextColor(primary ? Color.WHITE : ink);
                    button.setTextSize(15);
                    button.setTypeface(null, android.graphics.Typeface.BOLD);
                    button.setAllCaps(false);
                    button.setMinHeight(dp(primary ? 52 : 48));
                    button.setPadding(dp(14), dp(10), dp(14), dp(10));
                    button.setElevation(primary ? dp(3) : dp(1));
                } else {
                    button.setBackgroundResource(android.R.drawable.btn_default);
                    button.setTextColor(Color.BLACK);
                    button.setTextSize(14);
                    button.setTypeface(null, android.graphics.Typeface.NORMAL);
                    button.setAllCaps(true);
                    button.setMinHeight(0);
                    button.setElevation(0);
                }
            } else if (child instanceof TextView) {
                TextView label = (TextView) child;
                if (enabled) {
                    if ("portrait-subtitle".equals(label.getTag())) {
                        label.setBackgroundColor(Color.TRANSPARENT);
                        label.setTextColor(muted);
                        label.setTextSize(12);
                        label.setGravity(Gravity.CENTER);
                        label.setPadding(0, 0, 0, dp(8));
                        label.setTypeface(null, android.graphics.Typeface.NORMAL);
                    } else if ("portrait-section".equals(label.getTag())) {
                        label.setBackgroundColor(Color.TRANSPARENT);
                        label.setTextColor(blue);
                        label.setTextSize(14);
                        label.setTypeface(null, android.graphics.Typeface.BOLD);
                        label.setGravity(Gravity.CENTER_VERTICAL);
                        label.setPadding(dp(2), dp(13), dp(2), dp(7));
                    } else if (label == status || label == roomInfo) {
                        GradientDrawable bg = new GradientDrawable();
                        bg.setColor(Color.WHITE);
                        bg.setCornerRadius(dp(13));
                        bg.setStroke(dp(1), line);
                        label.setBackground(bg);
                        label.setTextColor(muted);
                        label.setTextSize(label == roomInfo ? 14 : 13);
                        label.setPadding(dp(14), dp(13), dp(14), dp(13));
                        label.setLineSpacing(dp(2), 1f);
                    } else if (i == 0) {
                        label.setBackgroundColor(Color.TRANSPARENT);
                        label.setTextColor(ink);
                        label.setTextSize(25);
                        label.setGravity(Gravity.CENTER_VERTICAL);
                        label.setPadding(0, dp(2), 0, dp(18));
                        label.setTypeface(null, android.graphics.Typeface.BOLD);
                    }
                } else {
                    label.setBackgroundColor(Color.TRANSPARENT);
                    label.setTextColor(Color.BLACK);
                    if ("portrait-section".equals(label.getTag())) {
                        label.setTextSize(14);
                        label.setPadding(0, 0, 0, 0);
                    } else if ("portrait-subtitle".equals(label.getTag())) {
                        label.setTextSize(12);
                        label.setPadding(0, 0, 0, 0);
                    }
                    label.setPadding(0, 0, 0, 0);
                    label.setTypeface(null, android.graphics.Typeface.NORMAL);
                    label.setTextSize(label == status ? 13 : (label == roomInfo ? 14 : 22));
                    label.setLineSpacing(0, 1f);
                }
            } else if (child instanceof LinearLayout) {
                LinearLayout row = (LinearLayout) child;
                for (int j = 0; j < row.getChildCount(); j++) {
                    View item = row.getChildAt(j);
                    if (item instanceof Button) {
                        Button button = (Button) item;
                        if (enabled) {
                            GradientDrawable bg = new GradientDrawable();
                            bg.setColor(Color.WHITE);
                            bg.setCornerRadius(dp(13));
                            bg.setStroke(dp(1), line);
                            button.setBackground(bg);
                            button.setTextColor(ink);
                            button.setTextSize(14);
                            button.setTypeface(null, android.graphics.Typeface.BOLD);
                            button.setAllCaps(false);
                            button.setMinHeight(dp(48));
                            button.setPadding(dp(5), dp(9), dp(5), dp(9));
                            button.setElevation(dp(1));
                            LinearLayout.LayoutParams itemParams =
                                    (LinearLayout.LayoutParams) button.getLayoutParams();
                            itemParams.setMargins(dp(3), 0, dp(3), 0);
                            button.setLayoutParams(itemParams);
                        } else {
                            button.setBackgroundResource(android.R.drawable.btn_default);
                            button.setTextColor(Color.BLACK);
                            button.setTextSize(14);
                            button.setTypeface(null, android.graphics.Typeface.NORMAL);
                            button.setAllCaps(true);
                            button.setMinHeight(0);
                            button.setPadding(dp(4), dp(2), dp(4), dp(2));
                            button.setElevation(0);
                            LinearLayout.LayoutParams itemParams =
                                    (LinearLayout.LayoutParams) button.getLayoutParams();
                            itemParams.setMargins(0, 0, 0, 0);
                            button.setLayoutParams(itemParams);
                        }
                    }
                }
            }
            if (child.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) child.getLayoutParams();
                lp.bottomMargin = enabled ? dp(i == 0 ? 10 : 11) : 0;
                child.setLayoutParams(lp);
            }
        }
    }

    private final Runnable hideTouchLockButton = () -> {
        if (touchLocked && touchLockButton != null) touchLockButton.setVisibility(View.GONE);
    };

    private void setTouchLocked(boolean locked) {
        touchLocked = locked;
        handler.removeCallbacks(hideTouchLockButton);
        if (playerView != null) playerView.setUseController(!locked);
        if (touchLockButton != null) {
            touchLockButton.setText(locked ? "🔒︎" : "🔓︎");
            touchLockButton.setContentDescription(locked ? "已锁定，点击解锁" : "锁定视频触控");
            if (locked) {
                touchLockButton.setVisibility(View.VISIBLE);
                handler.postDelayed(hideTouchLockButton, 2500);
            } else {
                touchLockButton.setVisibility(fullscreen && playerControllerVisible ? View.VISIBLE : View.GONE);
            }
        }
        updateFullscreenAspectButtonVisibility();
    }

    private void showTouchLockButtonTemporarily() {
        if (!touchLocked || touchLockButton == null) return;
        handler.removeCallbacks(hideTouchLockButton);
        touchLockButton.setVisibility(View.VISIBLE);
        handler.postDelayed(hideTouchLockButton, 2500);
    }

    private void updateTouchLockButtonVisibility() {
        if (touchLockButton != null && !touchLocked) {
            touchLockButton.setVisibility(
                    fullscreen && playerControllerVisible ? View.VISIBLE : View.GONE);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyResponsiveLayout();
    }

    private void updateFullscreenNetworkSpeedVisibility() {
        if (fullscreenNetworkSpeed != null) {
            fullscreenNetworkSpeed.setVisibility(
                    fullscreen && playerControllerVisible ? View.VISIBLE : View.GONE);
        }
    }

    private void updateFullscreenRoomInfoVisibility() {
        boolean show = fullscreen && playerControllerVisible;
        if (fullscreenRoomInfo != null) {
            fullscreenRoomInfo.setVisibility(show && !roomName.isEmpty()
                    && !role.isEmpty() ? View.VISIBLE : View.GONE);
        }
        if (fullscreenSyncInfo != null) {
            CharSequence message = fullscreenSyncInfo.getText();
            fullscreenSyncInfo.setVisibility(show && message != null && message.length() > 0
                    ? View.VISIBLE : View.GONE);
        }
    }

    private void updateFullscreenAspectButtonVisibility() {
        if (fullscreenAspectButton == null) return;
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        fullscreenAspectButton.setVisibility(
                fullscreen && landscape && playerControllerVisible && !touchLocked
                        ? View.VISIBLE : View.GONE);
    }

    private void enterFullscreen() {
        if (fullscreen) return;
        fullscreen = true;
        setTouchLocked(false);
        applyResponsiveLayout();
        updateFullscreenNetworkSpeedVisibility();
        updateFullscreenRoomInfoVisibility();
        updateFullscreenAspectButtonVisibility();
        configureEdgeToEdgeWindow(true);
        if (android.os.Build.VERSION.SDK_INT >= 20) root.requestApplyInsets();
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
    }

    private void exitFullscreen() {
        if (!fullscreen) return;
        fullscreen = false;
        updateFullscreenNetworkSpeedVisibility();
        updateFullscreenRoomInfoVisibility();
        updateFullscreenAspectButtonVisibility();
        setTouchLocked(false);
        configureEdgeToEdgeWindow(false);
        if (android.os.Build.VERSION.SDK_INT >= 20) root.requestApplyInsets();
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        applyResponsiveLayout();
    }

    @Override
    public void onBackPressed() {
        if (fullscreen) exitFullscreen();
        else super.onBackPressed();
    }


    private SecretKey roomEncryptionKey() throws Exception {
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

    private void initializePlayer() {
        TransferListener networkTransferListener = new TransferListener() {
            @Override public void onTransferInitializing(DataSource source, DataSpec dataSpec, boolean isNetwork) { }
            @Override public void onTransferStart(DataSource source, DataSpec dataSpec, boolean isNetwork) {
                String requestUrl = dataSpec.uri.toString();
                if (isM3u8Url(requestUrl)) {
                    logHlsDiagnostic("manifest_load role=" + role
                            + " network=" + isNetwork + " url=" + safeDiagnosticUrl(requestUrl));
                }
            }
            @Override public void onBytesTransferred(DataSource source, DataSpec dataSpec, boolean isNetwork, int bytesTransferred) {
                if (isNetwork && bytesTransferred > 0) {
                    networkBytesWindow.addAndGet(bytesTransferred);
                    networkBytesTotal.addAndGet(bytesTransferred);
                    String requestUrl = dataSpec.uri.toString();
                    String requestPath = dataSpec.uri.getPath();
                    String lowerPath = requestPath == null ? "" : requestPath.toLowerCase(java.util.Locale.US);
                    if (isM3u8Url(requestUrl) || isDashUrl(requestUrl) || isSmoothStreamingUrl(requestUrl)) {
                        networkManifestBytes.addAndGet(bytesTransferred);
                    } else if (lowerPath.endsWith(".ts") || lowerPath.endsWith(".m4s")
                            || lowerPath.endsWith(".m4v") || lowerPath.endsWith(".m4a")
                            || lowerPath.endsWith(".aac") || lowerPath.endsWith(".mp4")
                            || lowerPath.endsWith(".cmfv") || lowerPath.endsWith(".cmfa")) {
                        networkMediaBytes.addAndGet(bytesTransferred);
                    } else {
                        networkOtherBytes.addAndGet(bytesTransferred);
                    }
                }
            }
            @Override public void onTransferEnd(DataSource source, DataSpec dataSpec, boolean isNetwork) { }
        };
        androidx.media3.datasource.DefaultHttpDataSource.Factory httpDataSourceFactory =
                new androidx.media3.datasource.DefaultHttpDataSource.Factory()
                        .setUserAgent("VideoTogether-Android/1.0")
                        .setConnectTimeoutMs(15000)
                        .setReadTimeoutMs(30000)
                        .setAllowCrossProtocolRedirects(true);
        DataSource.Factory upstream = new DefaultDataSource.Factory(this, httpDataSourceFactory)
                .setTransferListener(networkTransferListener);
        DataSource.Factory roomAwareUpstream = () -> new RoomRelayDataSource(upstream.createDataSource());
        DataSource.Factory playbackDataSourceFactory = roomAwareUpstream;
        try {
            File cacheDir = new File(getCacheDir(), "video_prefetch");
            videoCache = new SimpleCache(cacheDir,
                    new LeastRecentlyUsedCacheEvictor(200L * 1024L * 1024L),
                    new StandaloneDatabaseProvider(this));
            // Keep Media3's default cache key (the complete request URI). In particular,
            // do not strip signed query parameters: different tokens may identify different
            // content, and normalizing them could serve one user's bytes to another request.
            CacheDataSource.Factory cacheFactory = new CacheDataSource.Factory()
                    .setCache(videoCache)
                    .setUpstreamDataSourceFactory(roomAwareUpstream)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    .setEventListener(new CacheDataSource.EventListener() {
                        @Override public void onCachedBytesRead(long cacheSizeBytes, long cachedBytesRead) {
                            if (cachedBytesRead > 0) cacheHitBytes.addAndGet(cachedBytesRead);
                        }
                        @Override public void onCacheIgnored(int reason) {
                            android.util.Log.d("VideoTogether", "Cache bypassed, reason=" + reason);
                        }
                    });
            // Never serve HLS playlists from the byte cache: live playlists must be
            // refreshed, while media segments and ordinary files remain cacheable.
            playbackDataSourceFactory =
                    () -> new HlsAwareCacheDataSource(cacheFactory, roomAwareUpstream);
        } catch (Exception cacheInitError) {
            // A damaged/unavailable cache must not prevent playback from starting.
            if (videoCache != null) {
                try { videoCache.release(); } catch (Exception ignored) { }
                videoCache = null;
            }
            status.setText("缓存暂不可用，已切换为网络直读播放。");
            android.util.Log.w("VideoTogether", "Cache initialization failed; using upstream playback",
                    cacheInitError);
        }
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(20000, 60000, 2000, 5000).build();
        DefaultMediaSourceFactory mediaSourceFactory = new DefaultMediaSourceFactory(playbackDataSourceFactory)
                .setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy(5));
        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(mediaSourceFactory)
                .setLoadControl(loadControl).build();
        playerView.setPlayer(player);
        // Restore the user's saved display mode without changing playback.
        videoResizeMode = getPreferences(MODE_PRIVATE).getInt("video_resize_mode", 0);
        applyVideoResizeMode(fullscreen ? videoResizeMode : 0);
        updateFullscreenAspectButtonLabel();
        playerView.setShutterBackgroundColor(Color.BLACK);
        playerView.setKeepContentOnPlayerReset(true);
        playerView.setUseController(true);
        // Keep the display awake only while video is actively playing.
        playerView.setKeepScreenOn(false);
        player.addListener(new Player.Listener() {
            @Override public void onIsPlayingChanged(boolean isPlaying) {
                playerView.setKeepScreenOn(isPlaying);
                logPendingRoomSeekState("is_playing_changed");
            }
            @Override public void onPositionDiscontinuity(
                    Player.PositionInfo oldPosition,
                    Player.PositionInfo newPosition,
                    @Player.DiscontinuityReason int reason) {
                long pendingAgeMs = android.os.SystemClock.elapsedRealtime()
                        - pendingRoomSyncSeekElapsedMs;
                if ("member".equals(role) && pendingRoomSyncSeekTargetMs >= 0
                        && pendingAgeMs >= 0 && pendingAgeMs <= 15000) {
                    logRoomSyncDiagnostic("room_seek_discontinuity role=member"
                            + " target_ms=" + pendingRoomSyncSeekTargetMs
                            + " old_position_ms=" + oldPosition.positionMs
                            + " new_position_ms=" + newPosition.positionMs
                            + " actual_ms=" + player.getCurrentPosition()
                            + " reason=" + reason
                            + " elapsed_ms=" + pendingAgeMs
                            + " media=" + safeDiagnosticUrl(getCurrentPlayerUrl()));
                    pendingRoomSyncSeekTargetMs = -1;
                    pendingRoomSyncSeekElapsedMs = 0;
                }
            }
            @Override public void onTracksChanged(Tracks tracks) {
                updateVideoTrackInfo(tracks);
                logSelectedTrackDiagnostics(tracks);
            }
            @Override public void onVideoSizeChanged(androidx.media3.common.VideoSize videoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoWidth = videoSize.width;
                    videoHeight = videoSize.height;
                    updatePlaybackInfoText();
                }
            }
            @Override public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_BUFFERING) {
                    logPendingRoomSeekState("state_buffering");
                    status.setText(playbackNetworkState.isWaitingForNetwork()
                            ? "网络连接已断开，等待网络恢复…"
                            : "正在缓冲视频…");
                }
                else if (state == Player.STATE_READY) {
                    logPendingRoomSeekState("state_ready");
                    playbackRetryAttempts = 0;
                    if (playbackRetryTask != null) handler.removeCallbacks(playbackRetryTask);
                    playbackRetryTask = null;
                    retryButton.setVisibility(View.GONE);
                    status.setText("播放就绪；播放缓存已启用（上限 200 MB）。");
                    int selectedTrackCount = 0;
                    if (player != null) {
                        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
                            for (int i = 0; i < group.length; i++) {
                                if (group.isTrackSelected(i)) selectedTrackCount++;
                            }
                        }
                    }
                    logHlsDiagnostic("state_ready role="
                            + (role == null || role.isEmpty() ? "standalone" : role)
                            + " media=" + safeDiagnosticUrl(player != null
                                    && player.getCurrentMediaItem() != null
                                    && player.getCurrentMediaItem().localConfiguration != null
                                    ? player.getCurrentMediaItem().localConfiguration.uri.toString() : "")
                            + " selected_track_count=" + selectedTrackCount);
                }
                else if (state == Player.STATE_ENDED) status.setText("播放结束。");
            }
            @Override public void onPlayerError(androidx.media3.common.PlaybackException error) {
                retryButton.setVisibility(View.VISIBLE);
                status.setText("播放失败（错误代码 " + error.errorCode + "）：" +
                        (error.getMessage() == null ? "未知错误" : error.getMessage()) +
                        "。正在检查是否可以自动恢复…");
                // Retry a failed current item a limited number of times, including
                // media-source/parser failures that are not classified as network I/O.
                // A bounded retry also gives temporary CDN/HLS playlist faults a chance
                // to recover without creating an endless reload loop.
                if (playbackRetryAttempts < 2 && player != null
                        && player.getCurrentMediaItem() != null) {
                    final long resumePosition = Math.max(0, player.getCurrentPosition());
                    final boolean resumePlayback = player.getPlayWhenReady();
                    final int attempt = ++playbackRetryAttempts;
                    if (playbackRetryTask != null) handler.removeCallbacks(playbackRetryTask);
                    playbackRetryTask = new Runnable() {
                        @Override public void run() {
                            // A scheduled retry must not race ahead of Android's
                            // network-loss callback. Wait without consuming another
                            // attempt; onAvailable() can accelerate this same task.
                            if (playbackNetworkState.isWaitingForNetwork()) {
                                status.setText("网络尚未恢复，等待连接后继续自动重试…");
                                handler.postDelayed(this, 2000L);
                                return;
                            }
                            playbackRetryTask = null;
                            if (player == null || player.getCurrentMediaItem() == null) return;
                            status.setText("播放异常，正在自动重新加载（第 " + attempt + "/2 次）…");
                            logHlsDiagnostic("playback_auto_reload role="
                                    + (role == null || role.isEmpty() ? "standalone" : role)
                                    + " attempt=" + attempt
                                    + " error_code=" + error.errorCode
                                    + " media=" + safeDiagnosticUrl(getCurrentPlayerUrl()));
                            // Live HLS has a moving playback window; do not seek it
                            // to an old absolute position after a reconnect.
                            if (!player.isCurrentMediaItemLive()) {
                                player.seekTo(resumePosition);
                            }
                            player.prepare();
                            if (resumePlayback) player.play(); else player.pause();
                        }
                    };
                    handler.postDelayed(playbackRetryTask, attempt * 2000L);
                } else {
                    logHlsDiagnostic("playback_auto_reload_exhausted role="
                            + (role == null || role.isEmpty() ? "standalone" : role)
                            + " attempts=" + playbackRetryAttempts
                            + " error_code=" + error.errorCode
                            + " media=" + safeDiagnosticUrl(getCurrentPlayerUrl()));
                    status.setText("播放失败（错误代码 " + error.errorCode + "）：" +
                            (error.getMessage() == null ? "未知错误" : error.getMessage()) +
                            "。自动重试已用完，请检查视频地址或网络后手动重试。");
                }
            }
        });
    }

    private boolean isRetryableNetworkPlaybackError(androidx.media3.common.PlaybackException error) {
        if (error == null) return false;
        // Retry generic I/O failures and connection/timeout errors. Do not
        // repeatedly retry permanent failures such as 404, invalid content,
        // unsupported media, or access-denied responses.
        if (error.errorCode == 2000 || error.errorCode == 2001 || error.errorCode == 2002) {
            return true;
        }
        Throwable cause = error;
        while (cause != null) {
            if (cause instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                int code = ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) cause).responseCode;
                return code == 408 || code == 429 || (code >= 500 && code <= 599);
            }
            cause = cause.getCause();
        }
        return false;
    }

    // Record selected adaptive tracks so room members can be compared without
    // exposing signed media URLs or request tokens.
    private void logSelectedTrackDiagnostics(Tracks tracks) {
        if (tracks == null) return;
        StringBuilder details = new StringBuilder();
        for (Tracks.Group group : tracks.getGroups()) {
            int type = group.getType();
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSelected(i)) continue;
                Format format = group.getTrackFormat(i);
                if (details.length() > 0) details.append(" | ");
                details.append("type=").append(type)
                        .append(",id=").append(format.id == null ? "" : format.id)
                        .append(",mime=").append(format.sampleMimeType == null ? "" : format.sampleMimeType)
                        .append(",codecs=").append(format.codecs == null ? "" : format.codecs)
                        .append(",size=").append(format.width).append("x").append(format.height)
                        .append(",bitrate=").append(format.averageBitrate > 0
                                ? format.averageBitrate : format.peakBitrate)
                        .append(",fps=").append(format.frameRate)
                        .append(",language=").append(format.language == null ? "" : format.language);
            }
        }
        logHlsDiagnostic("selected_tracks role="
                + (role == null || role.isEmpty() ? "standalone" : role)
                + " media=" + safeDiagnosticUrl(player != null && player.getCurrentMediaItem() != null
                        && player.getCurrentMediaItem().localConfiguration != null
                        ? player.getCurrentMediaItem().localConfiguration.uri.toString() : "")
                + " tracks=" + (details.length() == 0 ? "none" : details.toString()));
    }

    private void updateVideoTrackInfo(Tracks tracks) {
        videoBitrate = -1;
        videoFrameRate = -1f;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSelected(i)) continue;
                Format format = group.getTrackFormat(i);
                if (format.width > 0 && format.height > 0) {
                    videoWidth = format.width;
                    videoHeight = format.height;
                }
                videoBitrate = format.averageBitrate > 0
                        ? format.averageBitrate : format.peakBitrate;
                if (format.frameRate > 0) videoFrameRate = format.frameRate;
                break;
            }
            if (videoBitrate > 0 || videoWidth > 0 || videoFrameRate > 0) break;
        }
        updatePlaybackInfoText();
    }

    private void updatePlaybackInfoText() {
        if (playbackInfo == null) return;
        String resolution = videoWidth > 0 && videoHeight > 0
                ? videoWidth + "×" + videoHeight : "--";
        String bitrate = videoBitrate > 0
                ? (videoBitrate >= 1000000
                    ? String.format(java.util.Locale.US, "%.2f Mbps", videoBitrate / 1000000.0)
                    : String.format(java.util.Locale.US, "%.0f Kbps", videoBitrate / 1000.0))
                : "--";
        String fps = videoFrameRate > 0
                ? String.format(java.util.Locale.US, "%.0f FPS", videoFrameRate) : "--";
        playbackInfo.setText("分辨率 " + resolution + "  ·  码率 " + bitrate + "  ·  帧率 " + fps);
    }

    private void updatePlaybackInfoVisibility() {
        if (playbackInfo == null) return;
        // Playback details are shown only in landscape fullscreen, below network speed.
        playbackInfo.setVisibility(fullscreen && playerControllerVisible && player != null
                && player.getCurrentMediaItem() != null ? View.VISIBLE : View.GONE);
    }

    private boolean isDashUrl(String url) {
        if (url == null) return false;
        String path = android.net.Uri.parse(url).getPath();
        return path != null && path.toLowerCase(java.util.Locale.ROOT).endsWith(".mpd");
    }

    private boolean isSmoothStreamingUrl(String url) {
        if (url == null) return false;
        String path = android.net.Uri.parse(url).getPath();
        if (path == null) return false;
        path = path.toLowerCase(java.util.Locale.ROOT);
        return path.endsWith(".ism") || path.endsWith(".isml")
                || path.endsWith("/manifest");
    }

    private MediaItem buildMediaItem(String url) {
        MediaItem.Builder builder = new MediaItem.Builder().setUri(url);
        // Signed HLS URLs often carry query parameters; infer the playlist type
        // from the URL path so Media3 does not mistake it for a progressive file.
        // Infer adaptive streaming types from the URL path, ignoring signed query parameters.
        if (isM3u8Url(url)) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8);
        } else if (isDashUrl(url)) {
            builder.setMimeType(MimeTypes.APPLICATION_MPD);
        } else if (isSmoothStreamingUrl(url)) {
            builder.setMimeType(MimeTypes.APPLICATION_SS);
        }
        return builder.build();
    }

    private void startVideo() {
        String url = urlInput.getText().toString().trim();
        if (!(url.startsWith("https://") || url.startsWith("http://"))) {
            status.setText("请输入有效的 http/https 视频直链（支持 MP4、HLS、DASH 等格式）。");
            return;
        }
        getPreferences(MODE_PRIVATE).edit().putString("last_video_url", url).apply();
        if (playbackRetryTask != null) handler.removeCallbacks(playbackRetryTask);
        playbackRetryTask = null;
        playbackRetryAttempts = 0;
        retryButton.setVisibility(View.GONE);
        videoWidth = 0;
        videoHeight = 0;
        videoBitrate = -1;
        videoFrameRate = -1f;
        updatePlaybackInfoText();
        updatePlaybackInfoVisibility();
        player.setMediaItem(buildMediaItem(url));
        player.prepare();
        player.play();
        enterFullscreen();
        if ("master".equals(role)) sendRoomState(socketGeneration);
    }

    private void createRoom() {
        String name = roomInput.getText().toString().trim();
        if (name.isEmpty()) { status.setText("请先填写房间名称。"); return; }
        roomName = name;
        roomPassword = passwordInput.getText().toString();
        saveRoomCredentials();
        connectSocket("master");
        updateRoomInfo(-1);
        status.setText("正在创建房间并连接 VideoTogether 服务…");
    }

    private void joinRoom() {
        String name = roomInput.getText().toString().trim();
        if (name.isEmpty()) { status.setText("请先填写房间名称。"); return; }
        roomName = name;
        roomPassword = passwordInput.getText().toString();
        saveRoomCredentials();
        connectSocket("member");
        updateRoomInfo(-1);
        status.setText("正在加入房间…");
    }

    // Start a user-requested room session by invalidating callbacks from the
    // previous session before making the new session eligible for messages.
    private synchronized void prepareNewRoomSession(String newRole) {
        // Invalidate callbacks first, then switch role and publish the new session.
        socketGeneration++;
        clearRoomRelayState();
        // A newly created/joined room must not inherit clock calibration or
        // a pending four-timestamp sample from the previous room session.
        serverClockSynced = false;
        serverClockAnchorServerSeconds = 0;
        serverClockAnchorElapsedMs = 0;
        lastRoomUpdateSendLocalTimestamp = 0;
        lastRoomUpdateSendElapsedMs = 0;
        memberRoomUrl = "";
        initialMemberRoomSnapshotPending = "member".equals(newRole);
        memberMediaSourceGate.reset();
        role = newRole;
        leavingRoom = false;
    }

    private void connectSocket(String newRole) {
        // Automatic reconnects use connectSocketInternal() directly and retain
        // the current room; only an explicit create/join resets room relay state.
        prepareNewRoomSession(newRole);
        reconnectAttempts = 0;
        if (reconnectTask != null) handler.removeCallbacks(reconnectTask);
        connectSocketInternal();
    }

    private void connectSocketInternal() {
        final int generation = beginSocketGeneration();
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
                    syncServerClock(generation);
                    reconnectAttempts = 0;
                    if (reconnectTask != null) handler.removeCallbacks(reconnectTask);
                    if ("member".equals(role)) {
                        try {
                            JSONObject data = new JSONObject();
                            data.put("name", roomName);
                            data.put("password", roomPassword);
                            // Bind the join request to the socket that just opened;
                            // a room switch must not send old credentials on a new socket.
                            sendMessageForGeneration("/room/join", data, generation, "member");
                        } catch (Exception ignored) { }
                    } else {
                        sendRoomState(generation);
                    }
                    handler.removeCallbacks(roomHeartbeat);
                    handler.removeCallbacks(memberHeartbeat);
                    if ("master".equals(role)) {
                        handler.postDelayed(roomHeartbeat, 1000);
                    }
                    status.setText("已连接 VideoTogether 房间服务。");
                });
            }
            @Override public void onMessage(WebSocket webSocket, String message) {
                if (generation != socketGeneration || leavingRoom) return;
                String[] lines = message.split("\\n");
                for (String line : lines) handleRoomMessage(line, generation);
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
        // A delayed reconnect belongs only to the connection generation that
        // scheduled it. If the user creates/joins another room before the
        // delay expires, the old task must not open an extra socket for it.
        final int scheduledGeneration = socketGeneration;
        final String scheduledRole = role;
        final String scheduledRoomName = roomName;
        final String scheduledPassword = roomPassword;
        int exponent = Math.min(reconnectAttempts, 5);
        long delayMs = Math.min(30000L, 1000L * (1L << exponent));
        reconnectAttempts++;
        status.setText("房间连接中断，" + (delayMs / 1000) + " 秒后自动重连（第 " + reconnectAttempts + " 次）…");
        reconnectTask = () -> {
            if (scheduledGeneration != socketGeneration || leavingRoom
                    || !scheduledRole.equals(role)
                    || !scheduledRoomName.equals(roomName)
                    || !scheduledPassword.equals(roomPassword)
                    || isFinishing()) return;
            reconnectTask = null;
            connectSocketInternal();
        };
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

    // Send a message only through the exact room session that produced the
    // work item. The monitor is shared with session-generation transitions.
    private synchronized boolean sendMessageForGeneration(
            String method, JSONObject data, int expectedGeneration, String expectedRole) {
        if (expectedGeneration != socketGeneration || leavingRoom
                || !expectedRole.equals(role) || socket == null) {
            return false;
        }
        try {
            JSONObject msg = new JSONObject();
            msg.put("method", method);
            msg.put("data", data);
            return socket.send(msg.toString());
        } catch (Exception e) {
            status.setText("发送房间消息失败：" + e.getMessage());
            return false;
        }
    }

    private synchronized void sendRoomState(int expectedGeneration) {
        if (expectedGeneration != socketGeneration || leavingRoom || socket == null
                || !"master".equals(role) || player == null) return;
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
            sendMessageForGeneration("/room/update", data, expectedGeneration, "master");
        } catch (Exception e) {
            status.setText("同步房间状态失败：" + e.getMessage());
        }
    }

    private synchronized void sendMemberStatus(int expectedGeneration) {
        if (expectedGeneration != socketGeneration || leavingRoom || socket == null
                || !"member".equals(role)) return;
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
            sendMessageForGeneration("/room/update_member", data, expectedGeneration, "member");
        } catch (Exception e) {
            status.setText("更新成员状态失败：" + e.getMessage());
        }
    }

    private synchronized void handleRoomClockReply(JSONObject data, int messageGeneration) {
        // Clock calibration must be published under the same session lock as
        // generation changes, otherwise an old socket reply can overwrite the
        // new room's server-clock anchor after its initial callback check.
        if (messageGeneration != socketGeneration || leavingRoom) return;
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

    private void handleRoomMessage(String raw, int messageGeneration) {
        // Recheck on the callback thread as well as before dispatch. This keeps
        // a message from an old socket from updating clock/relay state if a
        // reconnect happens between the listener's initial check and parsing.
        if (messageGeneration != socketGeneration || leavingRoom) return;
        try {
            JSONObject msg = new JSONObject(raw);
            String method = msg.optString("method", "");
            JSONObject relayData = msg.optJSONObject("data");
            if ("replay_timestamp".equals(method) && relayData != null) {
                handleRoomClockReply(relayData, messageGeneration);
                return;
            }
            if ("m3u8_req".equals(method) && relayData != null) {
                if ("master".equals(role)) fetchAndReplyM3u8(relayData.optString("m3u8Url", ""), messageGeneration);
                return;
            }
            if ("url_req".equals(method) && relayData != null) {
                if ("master".equals(role)) fetchAndReplyRealUrl(
                        relayData.optString("m3u8Url", ""),
                        relayData.optInt("idx", -1),
                        relayData.optString("origin", ""),
                        messageGeneration);
                return;
            }
            if ("m3u8_resp".equals(method) && relayData != null) {
                // A reconnect can occur after the method's initial generation
                // check but before this response mutates the relay cache.
                if (messageGeneration != socketGeneration || leavingRoom || !"member".equals(role)) return;
                String requestedUrl = relayData.optString("m3u8Url", "");
                String content = relayData.optString("content", "");
                if (!requestedUrl.isEmpty() && !content.isEmpty()) {
                    android.util.Log.i("VT_HLS_DIAG", "playlist_received role=member url="
                            + safeDiagnosticUrl(requestedUrl) + " bytes="
                            + content.getBytes(StandardCharsets.UTF_8).length
                            + " sha256=" + playlistSha256(content));
                    cacheM3u8ContentAndWakeForGeneration(
                            requestedUrl, content, messageGeneration, "member");
                }
                return;
            }
            if ("url_resp".equals(method) && relayData != null) {
                if (messageGeneration != socketGeneration || leavingRoom || !"member".equals(role)) return;
                String origin = relayData.optString("origin", "");
                String real = relayData.optString("real", "");
                if (!origin.isEmpty() && !real.isEmpty()) {
                    cacheRealUrlForGeneration(origin, real, messageGeneration, "member");
                }
                return;
            }
            // The official server returns errors using the original request
            // method (including /room/join). Handle errors before requiring data,
            // otherwise wrong passwords and missing rooms are silently ignored.
            if (msg.has("errorMessage")) {
                String error = msg.optString("errorMessage", "未知房间错误");
                runOnUiThread(() -> {
                    if (messageGeneration != socketGeneration || leavingRoom) return;
                    status.setText("房间操作失败：" + error);
                });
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
            final long roomStateReceivedElapsedMs = android.os.SystemClock.elapsedRealtime();
            runOnUiThread(() -> {
                // A room response can already be queued on the UI thread when
                // the socket reconnects. Ignore it if it belongs to the old
                // connection, otherwise stale room state could rewind playback.
                if (messageGeneration != socketGeneration || leavingRoom) return;
                int count = stateData.optInt("memberCount", -1);
                updateRoomInfo(count);
                if ("member".equals(role)) {
                    double updateServerTime = stateData.optDouble("lastUpdateServerTime", 0);
                    double estimatedServerNow = serverClockSynced
                            ? serverClockAnchorServerSeconds
                                    + (android.os.SystemClock.elapsedRealtime() - serverClockAnchorElapsedMs) / 1000.0
                            : 0;
                    long serverStateAgeMs = serverClockSynced && updateServerTime > 0
                            ? Math.max(0, Math.min(60000, (long) ((estimatedServerNow - updateServerTime) * 1000)))
                            : -1;
                    logRoomSyncDiagnostic("room_state_delivery role=member method="
                            + method
                            + " receive_to_ui_ms="
                            + (android.os.SystemClock.elapsedRealtime() - roomStateReceivedElapsedMs)
                            + " server_state_age_ms=" + serverStateAgeMs
                            + " clock_synced=" + serverClockSynced);
                    if ("/room/update_member".equals(method)) {
                        // This is the response to the member's own heartbeat.
                        // Its room snapshot can lag behind the host broadcast;
                        // use it for membership only, never as a playback command.
                        logRoomSyncDiagnostic("room_member_snapshot_ignored role=member reason=heartbeat_response");
                    } else {
                        memberRoomUrl = stateData.optString("url", memberRoomUrl);
                        applyRemoteState(stateData, messageGeneration);
                    }
                    if ("/room/join".equals(method)) {
                        handler.removeCallbacks(memberHeartbeat);
                        sendMemberStatus(messageGeneration);
                        handler.postDelayed(memberHeartbeat, 1000);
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
    private void syncServerClock(int connectionGeneration) {
        if (http == null || connectionGeneration != socketGeneration || leavingRoom) return;
        // Take several samples and keep the shortest round trip. This reduces
        // midpoint error caused by transient network queueing.
        syncServerClockSample(connectionGeneration, 0, Long.MAX_VALUE, 0, 0);
    }

    private synchronized void syncServerClockSample(int connectionGeneration, int sample, long bestRttMs,
                                       double bestServerSeconds, long bestMidpointElapsedMs) {
        if (connectionGeneration != socketGeneration || leavingRoom) return;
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
                syncServerClockSample(connectionGeneration, sample + 1, bestRttMs,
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
                syncServerClockSample(connectionGeneration, sample + 1, nextBestRtt,
                        nextBestServerSeconds, nextBestMidpointElapsedMs);
            }
        });
    }

    private void logPendingRoomSeekState(String event) {
        if (!"member".equals(role) || pendingRoomSyncSeekTargetMs < 0) return;
        long ageMs = android.os.SystemClock.elapsedRealtime() - pendingRoomSyncSeekElapsedMs;
        if (ageMs < 0 || ageMs > 15000) {
            logRoomSyncDiagnostic("room_seek_diagnostic_expired role=member"
                    + " target_ms=" + pendingRoomSyncSeekTargetMs
                    + " age_ms=" + ageMs
                    + " event=" + event);
            pendingRoomSyncSeekTargetMs = -1;
            pendingRoomSyncSeekElapsedMs = 0;
            return;
        }
        logRoomSyncDiagnostic("room_seek_player_state role=member"
                + " event=" + event
                + " target_ms=" + pendingRoomSyncSeekTargetMs
                + " actual_ms=" + player.getCurrentPosition()
                + " player_state=" + player.getPlaybackState()
                + " play_when_ready=" + player.getPlayWhenReady()
                + " is_playing=" + player.isPlaying()
                + " age_ms=" + ageMs
                + " media=" + safeDiagnosticUrl(getCurrentPlayerUrl()));
    }

    private void applyRemoteState(JSONObject data, int messageGeneration) {
        if (messageGeneration != socketGeneration || leavingRoom || !"member".equals(role)) return;
        String remoteM3u8 = data.optString("m3u8Url", "");
        String rawRemoteUrl = data.optString("url", "");
        String remoteUrl = remoteM3u8.isEmpty() ? rawRemoteUrl : remoteM3u8;
        if (remoteM3u8.isEmpty() && isM3u8Url(getCurrentPlayerUrl())
                && isGenericPlayPageUrl(rawRemoteUrl)) {
            logRoomSyncDiagnostic("room_media_snapshot_ignored role=member"
                    + " reason=non_media_play_fallback url="
                    + safeDiagnosticUrl(rawRemoteUrl)
                    + " current=" + safeDiagnosticUrl(getCurrentPlayerUrl()));
            return;
        }
        if (remoteUrl.isEmpty()) return;
        // Compare against the actual player item, not the text field: the
        // field may contain a saved URL even though no media is prepared yet.
        String currentPlayerUrl = "";
        if (player.getCurrentMediaItem() != null
                && player.getCurrentMediaItem().localConfiguration != null) {
            currentPlayerUrl = player.getCurrentMediaItem().localConfiguration.uri.toString();
        }
        boolean remoteSourceChanged = !remoteUrl.equals(currentPlayerUrl);
        boolean mediaChanged = remoteSourceChanged;
        boolean initialRoomSnapshot = initialMemberRoomSnapshotPending;
        if (initialRoomSnapshot) {
            // Explicitly joining a room starts a new media session. Do not let
            // the previous room's still-loaded MediaItem block its first snapshot.
            initialMemberRoomSnapshotPending = false;
            memberMediaSourceGate.reset();
        } else if (remoteSourceChanged && !currentPlayerUrl.isEmpty()) {
            long nowElapsedMs = android.os.SystemClock.elapsedRealtime();
            boolean confirmed = memberMediaSourceGate.shouldApply(
                    remoteUrl, currentPlayerUrl, nowElapsedMs);
            if (!confirmed) {
                logRoomSyncDiagnostic("media_candidate role=member confirmations="
                        + memberMediaSourceGate.getConsecutiveUpdates()
                        + " url=" + safeDiagnosticUrl(remoteUrl)
                        + " current=" + safeDiagnosticUrl(currentPlayerUrl));
                mediaChanged = false;
            } else {
                logRoomSyncDiagnostic("media_switch_confirmed role=member url="
                        + safeDiagnosticUrl(remoteUrl)
                        + " previous=" + safeDiagnosticUrl(currentPlayerUrl));
            }
        } else {
            // With no previous item, the first room snapshot is safe to apply.
            memberMediaSourceGate.reset();
        }
        boolean mediaChangePending = remoteSourceChanged && !mediaChanged;
        logRoomSyncDiagnostic("room_media_sync role=member initial_snapshot="
                + initialRoomSnapshot + " url_field="
                + safeDiagnosticUrl(data.optString("url", ""))
                + " m3u8_field=" + safeDiagnosticUrl(data.optString("m3u8Url", ""))
                + " selected_remote=" + safeDiagnosticUrl(remoteUrl)
                + " current=" + safeDiagnosticUrl(currentPlayerUrl)
                + " pending=" + mediaChangePending
                + " candidate=" + safeDiagnosticUrl(memberMediaSourceGate.getCandidateUrl())
                + " confirmations=" + memberMediaSourceGate.getConsecutiveUpdates());
        // Do not ask the host for an HLS playlist until the candidate source has
        // been confirmed. The current URL still gets requested after reconnect.
        if ((!remoteSourceChanged || mediaChanged)
                && isM3u8Url(remoteUrl) && !remoteUrl.equals(lastRequestedM3u8Url)) {
            lastRequestedM3u8Url = remoteUrl;
            sendMessageForGeneration("m3u8_req", jsonData("m3u8Url", remoteUrl),
                    messageGeneration, "member");
        }
        if (mediaChanged) {
            // A room update may replace the failed item while its network retry
            // is still queued. Cancel that retry so it cannot prepare the old
            // room item over the newly synchronized media.
            if (playbackRetryTask != null) handler.removeCallbacks(playbackRetryTask);
            playbackRetryTask = null;
            playbackRetryAttempts = 0;
            urlInput.setText(remoteUrl);
            player.setMediaItem(buildMediaItem(remoteUrl));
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
        long signedDriftMs = player.getCurrentPosition() - target;
        // Correct a member that runs ahead more promptly than one that trails.
        // Keep the 1-second lag threshold to avoid unnecessary seeks during
        // normal network and buffering jitter while correcting persistent drift.
        boolean memberAhead = signedDriftMs > 800;
        boolean memberBehind = signedDriftMs < -1000;
        int syncPlayerState = player.getPlaybackState();
        boolean positionSeekExpected = mediaChanged
                || (!mediaChangePending && syncPlayerState == Player.STATE_READY
                && (memberAhead || memberBehind));
        if (mediaChanged || memberAhead || memberBehind) {
            logRoomSyncDiagnostic("room_position_sync role=member media="
                    + safeDiagnosticUrl(remoteUrl)
                    + " target_ms=" + target
                    + " actual_ms=" + player.getCurrentPosition()
                    + " drift_ms=" + signedDriftMs
                    + " player_state=" + syncPlayerState
                    + " paused=" + paused
                    + " playback_rate=" + data.optDouble("playbackRate", 1.0)
                    + " seek_expected=" + positionSeekExpected);
        }
        // Always apply the initial host position when a new item is loaded.
        // For an existing item, wait until playback is ready before correcting.
        // While a different source is only a candidate, its timestamp and
        // transport state belong to that candidate, not the currently loaded
        // item. Do not seek, pause, play or change speed on the old video.
        if (!mediaChangePending) {
            if (mediaChanged || (player.getPlaybackState() == Player.STATE_READY
                    && (memberAhead || memberBehind))) {
                long seekTargetMs = Math.max(0, target);
                pendingRoomSyncSeekTargetMs = seekTargetMs;
                pendingRoomSyncSeekElapsedMs = android.os.SystemClock.elapsedRealtime();
                logRoomSyncDiagnostic("room_seek_requested role=member"
                        + " target_ms=" + seekTargetMs
                        + " actual_before_ms=" + player.getCurrentPosition()
                        + " player_state=" + player.getPlaybackState()
                        + " media_changed=" + mediaChanged
                        + " media=" + safeDiagnosticUrl(remoteUrl));
                player.seekTo(seekTargetMs);
            }
            float speed = (float) data.optDouble("playbackRate", 1.0);
            if (speed >= 0.25f && speed <= 4.0f
                    && Math.abs(player.getPlaybackParameters().speed - speed) > 0.02f) {
                player.setPlaybackSpeed(speed);
            }
            if (paused) player.pause(); else player.play();
        }
        String syncMessage = "已同步房间：" + roomName + "（成员）";
        status.setText(syncMessage);
        if (fullscreenSyncInfo != null) {
            fullscreenSyncInfo.setText(syncMessage);
            updateFullscreenRoomInfoVisibility();
        }
    }



    // Route .m3u8 requests around SimpleCache so live playlists are always
    // fetched/refreshed; all media segments and non-playlist resources use cache.
    private final class HlsAwareCacheDataSource implements DataSource {
        private final DataSource.Factory cachedFactory;
        private final DataSource.Factory uncachedFactory;
        private final java.util.ArrayList<TransferListener> listeners = new java.util.ArrayList<>();
        private DataSource active;

        HlsAwareCacheDataSource(DataSource.Factory cachedFactory, DataSource.Factory uncachedFactory) {
            this.cachedFactory = cachedFactory;
            this.uncachedFactory = uncachedFactory;
        }

        @Override public void addTransferListener(TransferListener listener) {
            if (listener == null) return;
            listeners.add(listener);
            if (active != null) active.addTransferListener(listener);
        }

        @Override public long open(DataSpec dataSpec) throws IOException {
            String url = dataSpec.uri.toString();
            // Adaptive manifests can be live/dynamic; always fetch them fresh.
            active = (isM3u8Url(url) || isDashUrl(url) || isSmoothStreamingUrl(url))
                    ? uncachedFactory.createDataSource()
                    : cachedFactory.createDataSource();
            for (TransferListener listener : listeners) active.addTransferListener(listener);
            return active.open(dataSpec);
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (active == null) throw new IOException("DataSource 尚未打开");
            return active.read(buffer, offset, length);
        }

        @Override public Uri getUri() {
            return active == null ? null : active.getUri();
        }

        @Override public Map<String, List<String>> getResponseHeaders() {
            return active == null ? Collections.emptyMap() : active.getResponseHeaders();
        }

        @Override public void close() throws IOException {
            if (active != null) {
                try { active.close(); }
                finally { active = null; }
            }
        }
    }

    // Members consume playlist text relayed by the room host. Segment bytes
    // still come from the original URLs; this is not a media-byte proxy.
    private final class RoomRelayDataSource implements DataSource {
        private final DataSource upstream;
        private java.io.InputStream playlistStream;
        private android.net.Uri openedUri;
        private long playlistBytesRemaining = -1;
        // DataSource.close() may be called while open() is waiting for the host
        // to relay a playlist. Keep the waiter visible so cancellation is prompt.
        private volatile CountDownLatch pendingWaiter;
        private volatile boolean canceled;

        RoomRelayDataSource(DataSource upstream) { this.upstream = upstream; }

        @Override public void addTransferListener(TransferListener listener) {
            upstream.addTransferListener(listener);
        }

        @Override public long open(DataSpec dataSpec) throws IOException {
            canceled = false;
            pendingWaiter = null;
            String url = dataSpec.uri.toString();
            final int requestGeneration = socketGeneration;
            if ("member".equals(role) && isM3u8Url(url)) {
                if (leavingRoom) throw new IOException("房间已退出，取消 HLS 播放列表请求");
                String content = getFreshM3u8Content(url);
                if (requestGeneration != socketGeneration || leavingRoom || !"member".equals(role)) {
                    throw new IOException("房间连接已更新，取消旧的 HLS 播放列表请求");
                }
                if (content == null || content.isEmpty()) {
                    CountDownLatch waitFor = registerPlaylistRequestForGeneration(url, requestGeneration);
                    if (waitFor == null) {
                        throw new IOException("房间连接已更新，取消旧的 HLS 播放列表请求");
                    }
                    pendingWaiter = waitFor;
                    // close() may race with waiter publication. Recheck after
                    // publishing so a cancellation in that small window wakes it.
                    if (canceled) waitFor.countDown();
                    try {
                        if (!waitFor.await(12, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new IOException("等待房主转发 HLS 播放列表超时");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("等待 HLS 播放列表被中断", e);
                    } finally {
                        pendingWaiter = null;
                        pendingPlaylistRequests.remove(url, waitFor);
                    }
                    if (canceled) throw new IOException("HLS 播放列表请求已取消");
                    if (requestGeneration != socketGeneration || leavingRoom || !"member".equals(role)) {
                        throw new IOException("房间已切换，取消旧的 HLS 播放列表请求");
                    }
                    content = getFreshM3u8Content(url);
                }
                if (requestGeneration != socketGeneration || leavingRoom || !"member".equals(role)) {
                    throw new IOException("房间连接已更新，拒绝使用旧的 HLS 播放列表");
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
            // Media3 may cancel an in-flight load while another read is queued.
            // Fail that read explicitly instead of falling through to an upstream
            // source that has already been closed by close().
            if (canceled) throw new IOException("HLS 数据请求已取消");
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
            canceled = true;
            CountDownLatch waiter = pendingWaiter;
            if (waiter != null) waiter.countDown();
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

    // Advance the connection generation and invalidate old relay state under
    // the same monitor used by playlist-request registration/publication.
    private synchronized int beginSocketGeneration() {
        int generation = ++socketGeneration;
        clearRelayStateForNewConnection();
        // A timestamp echo from the previous WebSocket must never be matched
        // against the new connection's four-timestamp calibration sample.
        lastRoomUpdateSendLocalTimestamp = 0;
        lastRoomUpdateSendElapsedMs = 0;
        return generation;
    }

    private synchronized void clearRelayStateForNewConnection() {
        // A reconnect must not combine candidate confirmations from two sockets.
        memberMediaSourceGate.reset();
        // Keep cache invalidation and waiter cancellation atomic with response
        // publication, so an old response cannot wake a new session's waiter.
        clearM3u8ContentCache();
        lastRequestedM3u8Url = "";
        realUrlCache.clear();
        for (CountDownLatch pending : pendingPlaylistRequests.values()) pending.countDown();
        pendingPlaylistRequests.clear();
    }

    private synchronized CountDownLatch registerPlaylistRequestForGeneration(
            String url, int requestGeneration) {
        if (requestGeneration != socketGeneration || leavingRoom || !"member".equals(role)) {
            return null;
        }
        // Close the race between the caller's initial cache lookup and waiter
        // registration: a host response may have populated the cache in between.
        // Return an already-open latch so the caller immediately re-reads it.
        String cachedContent = getFreshM3u8Content(url);
        if (cachedContent != null && !cachedContent.isEmpty()) {
            return new CountDownLatch(0);
        }
        CountDownLatch latch = new CountDownLatch(1);
        CountDownLatch existing = pendingPlaylistRequests.putIfAbsent(url, latch);
        if (existing != null) return existing;
        // Send while holding the same monitor used by reconnect/exit cleanup.
        // A reconnect either happens before registration (rejected) or after
        // registration (and immediately wakes this latch during cleanup).
        if (!sendMessageForGeneration("m3u8_req", jsonData("m3u8Url", url),
                requestGeneration, "member")) {
            pendingPlaylistRequests.remove(url, latch);
            latch.countDown();
            return null;
        }
        return latch;
    }

    private synchronized boolean cacheRealUrlForGeneration(
            String origin, String real, int requestGeneration, String expectedRole) {
        if (requestGeneration != socketGeneration || leavingRoom
                || !expectedRole.equals(role)) {
            return false;
        }
        realUrlCache.put(origin, real);
        return true;
    }

    private synchronized boolean cacheM3u8ContentAndRealUrlForGeneration(
            String url, String content, String origin, String real,
            int requestGeneration, String expectedRole) {
        if (requestGeneration != socketGeneration || leavingRoom
                || !expectedRole.equals(role)) {
            return false;
        }
        cacheM3u8Content(url, content);
        realUrlCache.put(origin, real);
        return true;
    }

    private synchronized boolean cacheM3u8ContentAndWakeForGeneration(
            String url, String content, int requestGeneration, String expectedRole) {
        if (requestGeneration != socketGeneration || leavingRoom
                || !expectedRole.equals(role)) {
            return false;
        }
        cacheM3u8Content(url, content);
        CountDownLatch waiting = pendingPlaylistRequests.get(url);
        if (waiting != null) waiting.countDown();
        return true;
    }

    private synchronized void clearM3u8ContentCache() {
        m3u8ContentCache.clear();
        m3u8BaseUrlCache.clear();
        m3u8FetchedAt.clear();
    }

    // Live HLS playlists change frequently. Use a short cache window so
    // members do not repeatedly receive stale live-playlist snapshots.
    // elapsedRealtime is monotonic and is unaffected by wall-clock changes.
    private synchronized String getFreshM3u8Content(String url) {
        Long fetchedAt = m3u8FetchedAt.get(url);
        if (fetchedAt == null
                || android.os.SystemClock.elapsedRealtime() - fetchedAt > 1000) {
            m3u8ContentCache.remove(url);
            m3u8BaseUrlCache.remove(url);
            m3u8FetchedAt.remove(url);
            return null;
        }
        return m3u8ContentCache.get(url);
    }

    // Atomically validate the room generation and publish a playlist snapshot.
    // Reconnect/room-exit cache clearing uses the same monitor, so stale async
    // fetches cannot repopulate the cache after a newer session has cleared it.
    private synchronized boolean cacheM3u8ContentForGeneration(
            String url, String content, int requestGeneration, String expectedRole) {
        if (requestGeneration != socketGeneration || leavingRoom
                || !expectedRole.equals(role)) {
            return false;
        }
        cacheM3u8Content(url, content);
        return true;
    }

    // Publish a host playlist response while holding the session monitor.
    // This closes the gap between validating/caching an async result and
    // sending it: a room switch cannot invalidate the generation in between.
    private synchronized boolean cacheM3u8ContentAndSendForGeneration(
            String url, String content, String effectiveUrl, int requestGeneration, String expectedRole,
            WebSocket expectedSocket, String message) {
        if (requestGeneration != socketGeneration || leavingRoom
                || !expectedRole.equals(role) || socket != expectedSocket) {
            return false;
        }
        cacheM3u8Content(url, content);
        m3u8BaseUrlCache.put(url, effectiveUrl == null || effectiveUrl.isEmpty() ? url : effectiveUrl);
        return expectedSocket.send(message);
    }

    private synchronized boolean cacheRealUrlAndSendForGeneration(
            String origin, String real, int requestGeneration, String expectedRole,
            WebSocket expectedSocket, String message) {
        if (requestGeneration != socketGeneration || leavingRoom
                || !expectedRole.equals(role) || socket != expectedSocket) {
            return false;
        }
        realUrlCache.put(origin, real);
        return expectedSocket.send(message);
    }

    private synchronized void cacheM3u8Content(String url, String content) {
        long now = android.os.SystemClock.elapsedRealtime();
        // Drop abandoned playlist entries so changing live-playlist URLs cannot
        // grow the in-memory relay cache for the lifetime of a room.
        for (Map.Entry<String, Long> entry : m3u8FetchedAt.entrySet()) {
            if (now - entry.getValue() > 10000L) {
                String staleUrl = entry.getKey();
                m3u8FetchedAt.remove(staleUrl, entry.getValue());
                m3u8ContentCache.remove(staleUrl);
                m3u8BaseUrlCache.remove(staleUrl);
            }
        }
        // Keep a hard upper bound even if a source rotates playlist URLs rapidly.
        while (m3u8FetchedAt.size() >= 32 && !m3u8FetchedAt.containsKey(url)) {
            String oldestUrl = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<String, Long> entry : m3u8FetchedAt.entrySet()) {
                if (entry.getValue() < oldestAt) {
                    oldestAt = entry.getValue();
                    oldestUrl = entry.getKey();
                }
            }
            if (oldestUrl == null) break;
            m3u8FetchedAt.remove(oldestUrl, oldestAt);
            m3u8ContentCache.remove(oldestUrl);
            m3u8BaseUrlCache.remove(oldestUrl);
        }
        m3u8ContentCache.put(url, content);
        if (!m3u8BaseUrlCache.containsKey(url)) m3u8BaseUrlCache.put(url, url);
        m3u8FetchedAt.put(url, now);
    }

    // Keep a small in-memory copy so users can share HLS diagnostics without ADB.
    private void logHlsDiagnostic(String message) {
        String entry = System.currentTimeMillis() + " " + message;
        synchronized (hlsDiagnosticEntries) {
            hlsDiagnosticEntries.addLast(entry);
            while (hlsDiagnosticEntries.size() > MAX_HLS_DIAGNOSTIC_ENTRIES) {
                hlsDiagnosticEntries.removeFirst();
            }
        }
        android.util.Log.i("VT_HLS_DIAG", message);
    }

    // Keep room-sync diagnostics in the same in-app copy buffer while retaining
    // the dedicated Logcat tag for detailed timing analysis.
    private void logRoomSyncDiagnostic(String message) {
        String entry = System.currentTimeMillis() + " " + message;
        synchronized (hlsDiagnosticEntries) {
            hlsDiagnosticEntries.addLast(entry);
            while (hlsDiagnosticEntries.size() > MAX_HLS_DIAGNOSTIC_ENTRIES) {
                hlsDiagnosticEntries.removeFirst();
            }
        }
        android.util.Log.i("VT_ROOM_SYNC", message);
    }

    private void copyHlsDiagnostics() {
        StringBuilder output = new StringBuilder();
        synchronized (hlsDiagnosticEntries) {
            for (String entry : hlsDiagnosticEntries) {
                output.append(entry).append((char) 10);
            }
        }
        if (output.length() == 0) {
            output.append("暂无 HLS 诊断记录。请先播放视频并进入同步房间。");
        }
        android.content.ClipboardManager clipboard =
                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText(
                    "VideoTogether HLS diagnostics", output.toString()));
            if (status != null) status.setText("同步诊断日志已复制，可以粘贴发送。");
        }
    }

    // Diagnostic-only helpers: never write signed query parameters or fragments to logs.
    private String safeDiagnosticUrl(String url) {
        try {
            return Uri.parse(url).buildUpon().clearQuery().fragment(null).build().toString();
        } catch (Exception ignored) {
            return "[invalid-url]";
        }
    }

    private String playlistSha256(String content) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte value : digest) result.append(String.format(java.util.Locale.US, "%02x", value & 0xff));
            return result.toString();
        } catch (Exception ignored) {
            return "unavailable";
        }
    }

    private String getCurrentPlayerUrl() {
        if (player.getCurrentMediaItem() != null
                && player.getCurrentMediaItem().localConfiguration != null) {
            return player.getCurrentMediaItem().localConfiguration.uri.toString();
        }
        return "";
    }

    private boolean isGenericPlayPageUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        try {
            String path = Uri.parse(url).getPath();
            return path != null && ("/play".equalsIgnoreCase(path)
                    || "/play/".equalsIgnoreCase(path));
        } catch (Exception ignored) {
            return false;
        }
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

    // HLS tags such as EXT-X-KEY, EXT-X-MAP and EXT-X-MEDIA carry resource
    // URLs in quoted URI attributes rather than standalone playlist lines.
    // Make relative attribute URLs absolute against the final URL after redirects,
    // while preserving the original tag text and leaving invalid values untouched.
    private String resolveHlsUriAttributes(String content, String baseUrl) {
        return HlsPlaylistUriResolver.resolveUriAttributes(content, baseUrl);
    }

    // Resolve ordinary HLS playlist URI lines after CDN redirects.
    private String resolveHlsPlaylistUris(String content, String baseUrl) {
        return HlsPlaylistUriResolver.resolvePlaylistUris(content, baseUrl);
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
    private void fetchAndReplyM3u8(String m3u8Url, int messageGeneration) {
        if (m3u8Url == null || m3u8Url.isEmpty()) return;
        // Preserve the generation of the socket that delivered this request;
        // never adopt a newer room generation after a callback race.
        final int requestGeneration = messageGeneration;
        final WebSocket requestSocket = socket;
        if (requestGeneration != socketGeneration || requestSocket == null
                || !"master".equals(role) || leavingRoom) return;
        final String relayRequestKey = "playlist:" + m3u8Url;
        if (activeRelayRequests.putIfAbsent(relayRequestKey, Boolean.TRUE) != null) return;
        final CountDownLatch playlistFetchDone = new CountDownLatch(1);
        activePlaylistFetches.put(m3u8Url, playlistFetchDone);
        if (!relayFetchPermits.tryAcquire()) {
            activePlaylistFetches.remove(m3u8Url, playlistFetchDone);
            playlistFetchDone.countDown();
            activeRelayRequests.remove(relayRequestKey);
            runOnUiThread(() -> {
                if (requestGeneration == socketGeneration && !leavingRoom) {
                    status.setText("HLS 中继请求较多，请稍后重试。");
                }
            });
            return;
        }
        Thread relayWorker = new Thread(() -> {
            try {
                String content = getFreshM3u8Content(m3u8Url);
                String effectivePlaylistUrl = m3u8BaseUrlCache.getOrDefault(m3u8Url, m3u8Url);
                if (content == null) {
                    Request request = new Request.Builder().url(m3u8Url)
                            .header("User-Agent", "VideoTogether-Android/1.0").build();
                    okhttp3.Call relayCall = http.newBuilder()
                            .callTimeout(20, TimeUnit.SECONDS)
                            .build().newCall(request);
                    if (!registerRelayCall(relayCall, requestGeneration, requestSocket)) return;
                    try (Response response = relayCall.execute()) {
                        if (!response.isSuccessful() || response.body() == null) {
                            throw new IllegalStateException("HTTP " + response.code());
                        }
                        content = readPlaylistBody(response.body());
                        effectivePlaylistUrl = response.request().url().toString();
                    } finally {
                        unregisterRelayCall(relayCall);
                    }
                }
                // A playlist fetch may outlive the room. Never cache or relay its
                // result after leaving, reconnecting, or joining another room.
                if (requestGeneration != socketGeneration || socket != requestSocket
                        || leavingRoom || !"master".equals(role)) return;
                JSONObject data = new JSONObject();
                content = resolveHlsUriAttributes(content, effectivePlaylistUrl);
                content = resolveHlsPlaylistUris(content, effectivePlaylistUrl);
                android.util.Log.i("VT_HLS_DIAG", "playlist_sent role=master url="
                        + safeDiagnosticUrl(m3u8Url) + " effective="
                        + safeDiagnosticUrl(effectivePlaylistUrl) + " bytes="
                        + content.getBytes(StandardCharsets.UTF_8).length
                        + " sha256=" + playlistSha256(content));
                data.put("m3u8Url", m3u8Url);
                data.put("content", content);
                JSONObject message = new JSONObject();
                message.put("method", "m3u8_resp");
                message.put("data", data);
                if (!cacheM3u8ContentAndSendForGeneration(
                        m3u8Url, content, effectivePlaylistUrl, requestGeneration, "master",
                        requestSocket, message.toString())) return;
            } catch (Exception e) {
                if (requestGeneration == socketGeneration && socket == requestSocket
                        && !leavingRoom && "master".equals(role)) {
                    runOnUiThread(() -> status.setText("HLS 列表中继失败：" + e.getMessage()));
                }
            } finally {
                activePlaylistFetches.remove(m3u8Url, playlistFetchDone);
                playlistFetchDone.countDown();
                activeRelayRequests.remove(relayRequestKey);
                relayFetchPermits.release();
            }
        });
        try {
            relayWorker.start();
        } catch (RuntimeException startError) {
            activePlaylistFetches.remove(m3u8Url, playlistFetchDone);
            playlistFetchDone.countDown();
            activeRelayRequests.remove(relayRequestKey);
            relayFetchPermits.release();
            if (requestGeneration == socketGeneration && socket == requestSocket
                    && !leavingRoom && "master".equals(role)) {
                runOnUiThread(() -> status.setText("HLS 中继任务启动失败：" + startError.getMessage()));
            }
        }
    }

    private void fetchAndReplyRealUrl(String m3u8Url, int index, String origin, int messageGeneration) {
        if (m3u8Url == null || m3u8Url.isEmpty() || index < 0 || origin == null || origin.isEmpty()) return;
        final int requestGeneration = messageGeneration;
        final WebSocket requestSocket = socket;
        if (requestGeneration != socketGeneration || requestSocket == null
                || !"master".equals(role) || leavingRoom) return;
        final String relayRequestKey = "segment:" + m3u8Url + "#" + index + "@" + origin;
        if (activeRelayRequests.putIfAbsent(relayRequestKey, Boolean.TRUE) != null) return;
        // Bound every segment-resolution worker, including cache-hit paths where
        // no HTTP playlist fetch is needed. Otherwise unique requests can spawn
        // an unbounded number of short-lived threads.
        if (!relayFetchPermits.tryAcquire()) {
            activeRelayRequests.remove(relayRequestKey);
            if (requestGeneration == socketGeneration && socket == requestSocket
                    && !leavingRoom && "master".equals(role)) {
                runOnUiThread(() -> status.setText("HLS 中继请求较多，请稍后重试。"));
            }
            return;
        }
        Thread relayWorker = new Thread(() -> {
            try {
                String content = getFreshM3u8Content(m3u8Url);
                String effectivePlaylistUrl = m3u8BaseUrlCache.getOrDefault(m3u8Url, m3u8Url);
                if (content == null) {
                    CountDownLatch playlistFetch = activePlaylistFetches.get(m3u8Url);
                    if (playlistFetch != null) {
                        playlistFetch.await(20, TimeUnit.SECONDS);
                        if (requestGeneration != socketGeneration || socket != requestSocket
                                || leavingRoom || !"master".equals(role)) return;
                        content = getFreshM3u8Content(m3u8Url);
                        effectivePlaylistUrl = m3u8BaseUrlCache.getOrDefault(m3u8Url, m3u8Url);
                    }
                }
                if (content == null) {
                    Request request = new Request.Builder().url(m3u8Url)
                            .header("User-Agent", "VideoTogether-Android/1.0").build();
                    okhttp3.Call relayCall = http.newBuilder()
                            .callTimeout(20, TimeUnit.SECONDS)
                            .build().newCall(request);
                    if (!registerRelayCall(relayCall, requestGeneration, requestSocket)) return;
                    try (Response response = relayCall.execute()) {
                        if (!response.isSuccessful() || response.body() == null) {
                            throw new IllegalStateException("HTTP " + response.code());
                        }
                        content = readPlaylistBody(response.body());
                        effectivePlaylistUrl = response.request().url().toString();
                    } finally {
                        unregisterRelayCall(relayCall);
                    }
                }
                int current = 0;
                String resolved = null;
                for (String raw : content.split("\\r?\\n")) {
                    String line = raw.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    if (current++ == index) {
                        resolved = URI.create(effectivePlaylistUrl).resolve(line).toString();
                        break;
                    }
                }
                if (resolved == null) throw new IllegalStateException("播放列表中没有对应分片");
                if (requestGeneration != socketGeneration || socket != requestSocket
                        || leavingRoom || !"master".equals(role)) return;
                JSONObject data = new JSONObject();
                data.put("origin", origin);
                data.put("real", resolved);
                JSONObject message = new JSONObject();
                message.put("method", "url_resp");
                message.put("data", data);
                if (!cacheRealUrlAndSendForGeneration(
                        origin, resolved, requestGeneration, "master",
                        requestSocket, message.toString())) return;
            } catch (Exception e) {
                if (requestGeneration == socketGeneration && socket == requestSocket
                        && !leavingRoom && "master".equals(role)) {
                    runOnUiThread(() -> status.setText("HLS 分片地址中继失败：" + e.getMessage()));
                }
            } finally {
                activeRelayRequests.remove(relayRequestKey);
                relayFetchPermits.release();
            }
        });
        try {
            relayWorker.start();
        } catch (RuntimeException startError) {
            activeRelayRequests.remove(relayRequestKey);
            relayFetchPermits.release();
            if (requestGeneration == socketGeneration && socket == requestSocket
                    && !leavingRoom && "master".equals(role)) {
                runOnUiThread(() -> status.setText("HLS 中继任务启动失败：" + startError.getMessage()));
            }
        }
    }

    private synchronized boolean registerRelayCall(okhttp3.Call call, int generation,
            WebSocket requestSocket) {
        if (call == null || generation != socketGeneration || socket != requestSocket
                || leavingRoom || !"master".equals(role)) return false;
        activeRelayCalls.put(call, Boolean.TRUE);
        if (generation != socketGeneration || socket != requestSocket
                || leavingRoom || !"master".equals(role)) {
            activeRelayCalls.remove(call);
            call.cancel();
            return false;
        }
        return true;
    }

    private synchronized void unregisterRelayCall(okhttp3.Call call) {
        if (call != null) activeRelayCalls.remove(call);
    }

    private synchronized void clearRoomRelayState() {
        lastRequestedM3u8Url = "";
        // Clear playlist text and its timestamp under the same cache lock,
        // including when leaving a room while a Media3 load is in progress.
        clearM3u8ContentCache();
        realUrlCache.clear();
        // Cancel in-flight upstream HTTP reads from the previous room generation.
        for (okhttp3.Call call : activeRelayCalls.keySet()) call.cancel();
        activeRelayCalls.clear();
        // Wake any player threads waiting for a host playlist immediately.
        for (CountDownLatch pending : pendingPlaylistRequests.values()) pending.countDown();
        pendingPlaylistRequests.clear();
    }

    // Invalidate the active room session atomically with relay request
    // registration and response publication before tearing down the socket.
    private synchronized void invalidateRoomSession() {
        leavingRoom = true;
        socketGeneration++;
        clearRoomRelayState();
    }

    private void exitRoom() {
        invalidateRoomSession();
        if (reconnectTask != null) handler.removeCallbacks(reconnectTask);
        reconnectTask = null;
        role = "";
        roomName = "";
        roomPassword = "";
        handler.removeCallbacks(roomHeartbeat);
        handler.removeCallbacks(memberHeartbeat);
        memberRoomUrl = "";
        if (socket != null) {
            socket.close(1000, "leave room");
            socket = null;
        }
        status.setText("已退出房间。");
        if (fullscreenSyncInfo != null) fullscreenSyncInfo.setText("");
        updateRoomInfo(-1);
        updateFullscreenRoomInfoVisibility();
    }

    private void updateRoomInfo(int memberCount) {
        String roleLabel = "master".equals(role) ? "房主" : ("member".equals(role) ? "成员" : "未加入");
        String text = "房间：" + (roomName.isEmpty() ? "未加入" : roomName)
                + "  ·  " + roleLabel;
        if (memberCount >= 0) text += "  ·  在线 " + memberCount + " 人";
        // Keep room/member details exclusively in the fullscreen overlay.
        if (roomInfo != null) roomInfo.setText(text);
        if (fullscreenRoomInfo != null) {
            fullscreenRoomInfo.setText(text);
            updateFullscreenRoomInfoVisibility();
        }
    }

    // VideoTogether identifies the room host by tempUser. Persist it across app\n    // process restarts; generating a new UUID on every launch would make the server\n    // reject this device as a different host for an already-existing room.
    private void loadOrCreateTempUser() {
        android.content.SharedPreferences identity =
                getSharedPreferences("room_identity", MODE_PRIVATE);
        tempUser = identity.getString("temp_user", "");
        if (tempUser == null || tempUser.isEmpty()) {
            tempUser = UUID.randomUUID().toString();
            identity.edit().putString("temp_user", tempUser).commit();
        }
    }

    // Keep the last-used room and password locally. The password is encrypted
    // with Android Keystore AES-GCM rather than stored as readable text.
    private void saveRoomCredentials() {
        try {
            JSONObject values = new JSONObject();
            values.put("name", roomName);
            values.put("password", roomPassword);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            // Let Android Keystore generate the IV. The key is configured to
            // require randomized encryption and rejects caller-supplied IVs.
            cipher.init(Cipher.ENCRYPT_MODE, roomEncryptionKey());
            byte[] encrypted = cipher.doFinal(values.toString().getBytes(StandardCharsets.UTF_8));
            byte[] iv = cipher.getIV();
            byte[] all = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(encrypted, 0, all, iv.length, encrypted.length);
            String stored = Base64.encodeToString(all, Base64.NO_WRAP);
            boolean saved = getSharedPreferences("room_secure", MODE_PRIVATE).edit()
                    .putString("credentials", stored).commit();
            if (!saved) status.setText("房间信息写入失败，请检查设备存储空间。");
        } catch (Exception e) {
            status.setText("房间信息保存失败：" + e.getMessage());
        }
    }

    private void loadRoomCredentials() {
        try {
            String stored = getSharedPreferences("room_secure", MODE_PRIVATE)
                    .getString("credentials", "");
            if (stored.isEmpty()) return;
            byte[] all = Base64.decode(stored, Base64.NO_WRAP);
            if (all.length <= 12) return;
            byte[] iv = java.util.Arrays.copyOfRange(all, 0, 12);
            byte[] encrypted = java.util.Arrays.copyOfRange(all, 12, all.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, roomEncryptionKey(), new GCMParameterSpec(128, iv));
            JSONObject values = new JSONObject(new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8));
            roomInput.setText(values.optString("name", ""));
            passwordInput.setText(values.optString("password", ""));
        } catch (Exception e) {
            // A reset Keystore key or corrupted preference should not block startup.
            getSharedPreferences("room_secure", MODE_PRIVATE).edit().remove("credentials").apply();
        }
    }

    @Override protected void onStop() {
        super.onStop();
        if (player != null) player.pause();
    }

    @Override protected void onDestroy() {
        activityDestroyed.set(true);
        invalidateRoomSession();
        if (reconnectTask != null) handler.removeCallbacks(reconnectTask);
        handler.removeCallbacks(roomHeartbeat);
        handler.removeCallbacks(memberHeartbeat);
        handler.removeCallbacks(networkSpeedUpdater);
        handler.removeCallbacks(cacheDiagnosticsUpdater);
        cacheInfo = null;
        if (connectivityManager != null && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (Exception e) {
                android.util.Log.w("VideoTogether", "Unable to unregister network callback", e);
            }
            networkCallback = null;
        }
        playbackNetworkState.reset();
        if (playbackRetryTask != null) handler.removeCallbacks(playbackRetryTask);
        playbackRetryTask = null;
        if (socket != null) socket.close(1000, "activity destroyed");
        if (player != null) { player.release(); player = null; }
        // Release the cache only after any diagnostics scan already queued on
        // this single-thread executor has finished. This prevents shutdown from
        // racing getKeys()/getCachedSpans() against SimpleCache.release().
        final SimpleCache cacheToRelease = videoCache;
        videoCache = null;
        if (cacheToRelease != null) {
            try {
                cacheDiagnosticsExecutor.execute(() -> {
                    try {
                        cacheToRelease.release();
                    } catch (Exception cacheReleaseError) {
                        android.util.Log.w("VideoTogether",
                                "Cache release failed during shutdown", cacheReleaseError);
                    }
                });
            } catch (RejectedExecutionException rejected) {
                // Defensive fallback: the executor should still be open here.
                try {
                    cacheToRelease.release();
                } catch (Exception cacheReleaseError) {
                    android.util.Log.w("VideoTogether",
                            "Cache release failed during shutdown", cacheReleaseError);
                }
            }
        }
        cacheDiagnosticsExecutor.shutdown();
        if (http != null) http.dispatcher().executorService().shutdown();
        super.onDestroy();
    }
}
