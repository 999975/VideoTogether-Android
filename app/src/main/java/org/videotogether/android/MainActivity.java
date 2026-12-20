package org.videotogether.android;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;

import java.io.File;

public class MainActivity extends Activity {
    private ExoPlayer player;
    private SimpleCache videoCache;
    private PlayerView playerView;
    private EditText urlInput;
    private TextView status;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(16, 16, 16, 16);

        TextView title = new TextView(this);
        title.setText("VideoTogether Android");
        title.setTextSize(23);
        title.setGravity(Gravity.CENTER);
        root.addView(title, new LinearLayout.LayoutParams(-1, -2));

        urlInput = new EditText(this);
        urlInput.setSingleLine(true);
        urlInput.setHint("粘贴 MP4 / HLS(m3u8) 视频直链");
        root.addView(urlInput, new LinearLayout.LayoutParams(-1, -2));

        Button play = new Button(this);
        play.setText("播放视频（自动预缓存）");
        root.addView(play, new LinearLayout.LayoutParams(-1, -2));

        playerView = new PlayerView(this);
        root.addView(playerView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        status = new TextView(this);
        status.setText("预缓存已启用：播放时自动缓存后续数据，最多占用 512 MB；旧缓存会自动清理。");
        status.setTextSize(14);
        root.addView(status, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
        play.setOnClickListener(v -> startVideo());
        initializePlayer();
    }

    private void initializePlayer() {
        File cacheDir = new File(getCacheDir(), "video_prefetch");
        videoCache = new SimpleCache(cacheDir,
                new LeastRecentlyUsedCacheEvictor(512L * 1024L * 1024L),
                new StandaloneDatabaseProvider(this));

        DataSource.Factory upstream = new DefaultDataSource.Factory(this);
        CacheDataSource.Factory cacheFactory = new CacheDataSource.Factory()
                .setCache(videoCache)
                .setUpstreamDataSourceFactory(upstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);

        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(15000, 60000, 1500, 3000)
                .build();

        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(cacheFactory))
                .setLoadControl(loadControl)
                .build();
        playerView.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState == Player.STATE_BUFFERING) {
                    status.setText("正在缓冲并预缓存后续视频数据…");
                } else if (playbackState == Player.STATE_READY) {
                    status.setText("播放就绪：后续数据会自动预缓存（缓存上限 512 MB）。");
                } else if (playbackState == Player.STATE_ENDED) {
                    status.setText("播放结束。缓存保留在应用临时缓存中，系统可能回收。");
                }
            }
        });
    }

    private void startVideo() {
        String url = urlInput.getText().toString().trim();
        if (!(url.startsWith("https://") || url.startsWith("http://"))) {
            status.setText("请输入有效的 http 或 https 视频直链（MP4 或 m3u8）。");
            return;
        }
        player.setMediaItem(MediaItem.fromUri(url));
        player.prepare();
        player.play();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (player != null) player.pause();
    }

    @Override
    protected void onDestroy() {
        if (player != null) {
            player.release();
            player = null;
        }
        if (videoCache != null) {
            videoCache.release();
            videoCache = null;
        }
        super.onDestroy();
    }
}
