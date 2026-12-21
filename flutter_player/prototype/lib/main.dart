import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:yl_player/yl_player.dart';
import 'package:webview_flutter/webview_flutter.dart';

import 'room_client.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  await SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
  runApp(const VideoTogetherFlutterApp());
}

class VideoTogetherFlutterApp extends StatelessWidget {
  const VideoTogetherFlutterApp({super.key});

  @override
  Widget build(BuildContext context) => MaterialApp(
        debugShowCheckedModeBanner: false,
        theme: ThemeData(
          brightness: Brightness.dark,
          colorScheme: ColorScheme.fromSeed(
            seedColor: const Color(0xFF3B82F6),
            brightness: Brightness.dark,
          ),
          scaffoldBackgroundColor: const Color(0xFF0A0F1B),
          useMaterial3: true,
        ),
        home: const PlayerPage(),
      );
}

class PlayerPage extends StatefulWidget {
  const PlayerPage({super.key});

  @override
  State<PlayerPage> createState() => _PlayerPageState();
}

class _PlayerPageState extends State<PlayerPage> {
  final TextEditingController _url = TextEditingController();
  final TextEditingController _roomName = TextEditingController();
  final TextEditingController _roomPassword = TextEditingController();
  final VideoTogetherRoomClient _roomClient = VideoTogetherRoomClient();
  VideoTogetherRoomState? _roomState;
  StreamSubscription<VideoTogetherRoomState>? _roomSubscription;
  StreamSubscription<YlPlayerState>? _playerStateSubscription;
  late final Future<YlPlayerController> _playerFuture;
  YlPlaybackSession? _session;
  WebViewController? _webController;
  Timer? _webSyncTimer;
  bool _webMode = false;
  bool _busy = false;
  bool _playing = false;
  bool _roomConnecting = false;
  bool _roomJoined = false;
  bool _applyingRemotePlayback = false;
  String _currentUrl = '';
  String _status = '请输入 MP4 或 M3U8 视频地址';
  int _generation = 0;

  @override
  void initState() {
    super.initState();
    _roomSubscription = _roomClient.states.listen((state) {
      if (!mounted) return;
      setState(() {
        _roomState = state;
        if (state.status == '已成功加入房间') {
          _roomJoined = true;
        } else if (state.status == '加入房间失败' ||
            state.status == '房间连接已断开') {
          _roomJoined = false;
        }
      });
      if (state.role == VideoTogetherRoomRole.member && state.videoUrl.isNotEmpty) {
        unawaited(_applyRemotePlayback(state));
      }
    });
    VideoTogetherRoomClient.loadLastRoom().then((saved) {
      if (!mounted) return;
      if (_roomName.text.isEmpty) _roomName.text = saved['name'] ?? '';
    });
    _playerFuture = YlPlayerController.create(
      options: const YlPlayerOptions(
        audioPolicy: YlAudioPolicy.pluginManagedMediaPlayback,
      ),
    );
    _playerFuture.then((player) {
      if (!mounted) return;
      _playerStateSubscription = player.states.listen((state) {
        if (!mounted || _roomState?.role != VideoTogetherRoomRole.host) return;
        _roomClient.updatePlayback(
          url: _currentUrl,
          currentTime: state.timeline.position.inMilliseconds / 1000.0,
          paused: state.status != YlPlaybackStatus.playing,
        );
      });
    });
  }

  @override
  void dispose() {
    _generation++;
    _webSyncTimer?.cancel();
    _url.dispose();
    _roomName.dispose();
    _roomPassword.dispose();
    unawaited(_roomSubscription?.cancel());
    unawaited(_playerStateSubscription?.cancel());
    unawaited(_roomClient.dispose());
    unawaited(_disposePlayer());
    super.dispose();
  }

  Future<void> _disposePlayer() async {
    try {
      final player = await _playerFuture;
      await player.dispose();
    } catch (_) {
      // Player creation failure is already shown in the UI.
    }
  }

  void _setStatus(String value, {bool busy = false}) {
    if (!mounted) return;
    setState(() {
      _status = value;
      _busy = busy;
    });
  }

  String _errorText(Object error) {
    if (error is YlPlayerException) return error.failure.message;
    return error.toString();
  }

  Future<void> _connectRoom(VideoTogetherRoomRole role) async {
    final name = _roomName.text.trim();
    if (name.isEmpty) {
      _setStatus('请先填写房间名称');
      return;
    }
    if (_roomConnecting || _roomJoined) return;
    setState(() => _roomConnecting = true);
    try {
      await _roomClient.connect(
        roomName: name,
        password: _roomPassword.text,
        role: role,
      );
    } finally {
      if (mounted) setState(() => _roomConnecting = false);
    }
  }

  Future<void> _leaveRoom() async {
    await _roomClient.leave();
    if (mounted) {
      setState(() {
        _roomState = null;
        _roomJoined = false;
        _roomConnecting = false;
      });
    }
  }

  bool _isWebEntry(Uri uri) {
    final path = uri.path.toLowerCase();
    return path == '/play' || path.endsWith('/play');
  }

  Future<void> _startWebPlayback(Uri uri, String raw, int generation) async {
    _webSyncTimer?.cancel();
    final controller = WebViewController();
    await controller.setJavaScriptMode(JavaScriptMode.unrestricted);
    await controller.setBackgroundColor(const Color(0xFF000000));
    await controller.loadRequest(uri);
    if (!mounted || generation != _generation) return;
    _webController = controller;
    _webMode = true;
    _session = null;
    _currentUrl = raw;
    _playing = true;
    _busy = false;
    _status = '网页播放器已打开；正在检测视频控件';
    if (_roomState?.role == VideoTogetherRoomRole.host) {
      _roomClient.updatePlayback(url: raw, currentTime: 0, paused: false);
      _webSyncTimer = Timer.periodic(
        const Duration(seconds: 1),
        (_) => unawaited(_syncWebHostState()),
      );
    }
    if (mounted) setState(() {});
  }

  Future<void> _syncWebHostState() async {
    final controller = _webController;
    if (controller == null || _roomState?.role != VideoTogetherRoomRole.host) return;
    try {
      final result = await controller.runJavaScriptReturningResult(
        "JSON.stringify((()=>{const v=document.querySelector('video');return v?{time:v.currentTime||0,paused:v.paused,rate:v.playbackRate||1,ready:v.readyState>0}:null})())",
      );
      final value = jsonDecode(result.toString());
      if (value is Map && value['ready'] == true) {
        _roomClient.updatePlayback(
          url: _currentUrl,
          currentTime: (value['time'] as num?)?.toDouble() ?? 0,
          paused: value['paused'] == true,
          playbackRate: (value['rate'] as num?)?.toDouble() ?? 1,
        );
      }
    } catch (_) {
      // A page may not expose a same-origin HTML5 video element.
    }
  }

  Future<void> _applyWebRemotePlayback(VideoTogetherRoomState state) async {
    final uri = Uri.tryParse(state.videoUrl);
    if (uri == null) {
      return;
    }
    if (_webController == null || _currentUrl != state.videoUrl || !_webMode) {
      final controller = WebViewController();
      await controller.setJavaScriptMode(JavaScriptMode.unrestricted);
      await controller.setBackgroundColor(const Color(0xFF000000));
      await controller.loadRequest(uri);
      if (!mounted) {
        return;
      }
      _webController = controller;
      _webMode = true;
      _session = null;
      _currentUrl = state.videoUrl;
      if (mounted) {
        setState(() {
          _url.text = state.videoUrl;
          _status = '已打开房主网页，正在等待视频控件';
        });
      }
    }
    final controller = _webController;
    if (controller == null) {
      return;
    }
    final time = state.currentTime.toStringAsFixed(3);
    final rate = state.playbackRate.toStringAsFixed(3);
    final paused = state.paused ? 'true' : 'false';
    final script = "(()=>{const v=document.querySelector('video');if(!v)return false;try{v.playbackRate=$rate;if(Math.abs((v.currentTime||0)-$time)>1.8)v.currentTime=$time;if($paused){v.pause();}else{const p=v.play();if(p&&p.catch)p.catch(()=>{});}return true;}catch(e){return false;}})()";
    final applied = await controller.runJavaScriptReturningResult(script);
    if (mounted) {
      setState(() {
        _playing = !state.paused;
        _status = applied.toString() == 'true'
            ? '已同步网页视频状态'
            : '网页已打开，但暂未找到可控制的视频元素';
      });
    }
  }

  Future<void> _load(YlPlayerController player) async {
    final raw = _url.text.trim();
    final uri = Uri.tryParse(raw);
    if (uri == null ||
        (uri.scheme != 'http' && uri.scheme != 'https') ||
        uri.host.isEmpty) {
      _setStatus('视频地址无效，请输入完整的 HTTP / HTTPS 链接');
      return;
    }

    final generation = ++_generation;
    _currentUrl = raw;
    _setStatus('正在连接视频源…', busy: true);
    try {
      if (_isWebEntry(uri)) {
        await _startWebPlayback(uri, raw, generation);
        return;
      }
      _webSyncTimer?.cancel();
      _webController = null;
      _webMode = false;
      final session = await player.load(
        YlNetworkSource(uri, intent: YlStreamIntent.onDemand),
        options: const YlLoadOptions(
          bufferStrategy: YlBufferStrategy.automatic(),
        ),
      );
      if (!mounted || generation != _generation) return;
      _session = session;
      await session.ready;
      if (!mounted || generation != _generation) return;
      await session.play();
      if (!mounted || generation != _generation) return;
      setState(() {
        _playing = true;
        _busy = false;
        _status = '播放器已就绪，正在播放';
      });
      unawaited(_waitForFirstFrame(session, generation));
    } catch (error) {
      if (mounted && generation == _generation) {
        setState(() {
          _busy = false;
          _playing = false;
          _status = '播放失败：${_errorText(error)}';
        });
      }
    }
  }

  Future<void> _waitForFirstFrame(
    YlPlaybackSession session,
    int generation,
  ) async {
    try {
      await session.firstFrame;
      if (mounted && generation == _generation &&
          identical(_session, session)) {
        _setStatus('视频画面已显示');
      }
    } catch (error) {
      if (mounted && generation == _generation &&
          identical(_session, session)) {
        _setStatus('视频画面启动失败：${_errorText(error)}');
      }
    }
  }

  Future<void> _applyRemotePlayback(VideoTogetherRoomState state) async {
    if (_applyingRemotePlayback ||
        state.role != VideoTogetherRoomRole.member ||
        state.videoUrl.isEmpty) {
      return;
    }
    _applyingRemotePlayback = true;
    try {
      if (_isWebEntry(Uri.parse(state.videoUrl))) {
        await _applyWebRemotePlayback(state);
        return;
      }
      final player = await _playerFuture;
      if (_currentUrl != state.videoUrl || _session == null || _webMode) {
        _webMode = false;
        _webController = null;
        _url.text = state.videoUrl;
        final uri = Uri.tryParse(state.videoUrl);
        if (uri == null || (uri.scheme != 'http' && uri.scheme != 'https')) {
          _setStatus('房主发送的视频地址无效');
          return;
        }
        final session = await player.load(
          YlNetworkSource(uri, intent: YlStreamIntent.onDemand),
          options: const YlLoadOptions(
            bufferStrategy: YlBufferStrategy.automatic(),
          ),
        );
        _session = session;
        await session.ready;
        _currentUrl = state.videoUrl;
      }
      final session = _session;
      if (session == null) return;
      final target = Duration(milliseconds: (state.currentTime * 1000).round());
      final current = player.state.timeline.position;
      if ((current - target).inMilliseconds.abs() > 1800) {
        await session.seekTo(target);
      }
      await session.setPlaybackSpeed(state.playbackRate);
      if (state.paused) {
        await session.pause();
      } else {
        await session.play();
      }
      if (mounted) {
        setState(() {
          _playing = !state.paused;
          _busy = false;
          _status = '已同步房主播放状态';
        });
      }
    } catch (error) {
      _setStatus('同步房主播放状态失败：${_errorText(error)}');
    } finally {
      _applyingRemotePlayback = false;
    }
  }

  Future<void> _togglePlayback() async {
    if (_webMode && _webController != null) {
      try {
        final action = _playing ? 'pause()' : 'play()';
        await _webController!.runJavaScript("(()=>{const v=document.querySelector('video');if(!v)return false;const p=v.$action;if(p&&p.catch)p.catch(()=>{});return true;})()");
        if (!mounted) return;
        setState(() { _playing = !_playing; _status = _playing ? '正在播放网页视频' : '网页视频已暂停'; });
      } catch (error) { _setStatus('网页播放控制失败：$error'); }
      return;
    }
    final session = _session;
    if (session == null) return;
    try {
      if (_playing) {
        await session.pause();
      } else {
        await session.play();
      }
      if (!mounted) return;
      setState(() {
        _playing = !_playing;
        _status = _playing ? '正在播放' : '已暂停';
      });
    } catch (error) {
      _setStatus('播放控制失败：${_errorText(error)}');
    }
  }

  Future<void> _stop(YlPlayerController player) async {
    final generation = ++_generation;
    try {
      _webSyncTimer?.cancel();
      _webSyncTimer = null;
      _webController = null;
      _webMode = false;
      await player.stop();
      if (!mounted || generation != _generation) return;
      setState(() {
        _session = null;
        _currentUrl = '';
        _playing = false;
        _busy = false;
        _status = '已停止';
      });
    } catch (error) {
      _setStatus('停止失败：${_errorText(error)}');
    }
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        body: SafeArea(
          child: FutureBuilder<YlPlayerController>(
            future: _playerFuture,
            builder: (context, snapshot) {
              if (snapshot.hasError) {
                return Center(
                  child: Text('播放器初始化失败：${snapshot.error}'),
                );
              }
              final player = snapshot.data;
              if (player == null) {
                return const Center(child: CircularProgressIndicator());
              }
              return Column(
                children: [
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 12, 16, 8),
                    child: Row(
                      children: [
                        const Icon(Icons.play_circle_fill,
                            color: Color(0xFF60A5FA), size: 28),
                        const SizedBox(width: 9),
                        const Expanded(
                          child: Text(
                            'VideoTogether',
                            style: TextStyle(
                              fontSize: 20,
                              fontWeight: FontWeight.bold,
                            ),
                          ),
                        ),
                        const Text('Flutter · WebView / yl_player',
                            style: TextStyle(color: Colors.white54)),
                      ],
                    ),
                  ),
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 4, 16, 8),
                    child: Container(
                      padding: const EdgeInsets.all(12),
                      decoration: BoxDecoration(
                        color: const Color(0xFF182235),
                        borderRadius: BorderRadius.circular(14),
                      ),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Row(
                            children: [
                              const Icon(Icons.groups, color: Color(0xFF60A5FA)),
                              const SizedBox(width: 8),
                              const Expanded(
                                child: Text('一起观看', style: TextStyle(fontWeight: FontWeight.bold)),
                              ),
                              if (_roomState != null)
                                Text(
                                  '${_roomState!.memberCount} 人在线',
                                  style: const TextStyle(color: Color(0xFF93C5FD), fontWeight: FontWeight.w600),
                                ),
                            ],
                          ),
                          const SizedBox(height: 8),
                          TextField(
                            controller: _roomName,
                            decoration: const InputDecoration(
                              hintText: '房间名称（会记住上次使用的房间）',
                              isDense: true,
                              border: OutlineInputBorder(),
                            ),
                          ),
                          const SizedBox(height: 8),
                          TextField(
                            controller: _roomPassword,
                            obscureText: true,
                            decoration: const InputDecoration(
                              hintText: '房间密码（可选，不会保存密码）',
                              isDense: true,
                              border: OutlineInputBorder(),
                            ),
                          ),
                          const SizedBox(height: 8),
                          Row(
                            children: [
                              Expanded(
                                child: FilledButton(
                                  onPressed: (!_roomConnecting && !_roomJoined)
                                      ? () => _connectRoom(VideoTogetherRoomRole.host)
                                      : null,
                                  child: const Text('创建房间'),
                                ),
                              ),
                              const SizedBox(width: 8),
                              Expanded(
                                child: OutlinedButton(
                                  onPressed: (!_roomConnecting && !_roomJoined)
                                      ? () => _connectRoom(VideoTogetherRoomRole.member)
                                      : null,
                                  child: const Text('加入房间'),
                                ),
                              ),
                              const SizedBox(width: 8),
                              IconButton(
                                tooltip: '退出房间',
                                onPressed: _roomJoined ? _leaveRoom : null,
                                icon: const Icon(Icons.logout),
                              ),
                            ],
                          ),
                          if (_roomState != null)
                            Align(
                              alignment: Alignment.centerLeft,
                              child: Text(
                                '${_roomState!.status} · ${_roomState!.role == VideoTogetherRoomRole.host ? '房主' : '成员'}',
                                style: const TextStyle(color: Colors.white60, fontSize: 12),
                              ),
                            ),
                          if (_roomState?.error != null)
                            Align(
                              alignment: Alignment.centerLeft,
                              child: Text(
                                _roomState!.error!,
                                style: const TextStyle(color: Colors.redAccent, fontSize: 12),
                              ),
                            ),
                        ],
                      ),
                    ),
                  ),
                  Expanded(
                    child: Center(
                      child: AspectRatio(
                        aspectRatio: 16 / 9,
                        child: ColoredBox(
                          color: Colors.black,
                          child: Stack(
                            fit: StackFit.expand,
                            children: [
                              if (_webMode && _webController != null)
                                WebViewWidget(controller: _webController!)
                              else
                                YlPlayerView(
                                  controller: player,
                                  placeholder: const Center(
                                    child: CircularProgressIndicator(),
                                  ),
                                ),
                              if (_busy)
                                const Center(
                                  child: CircularProgressIndicator(),
                                ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ),
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 12, 16, 16),
                    child: Column(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        TextField(
                          controller: _url,
                          keyboardType: TextInputType.url,
                          decoration: InputDecoration(
                            hintText: '粘贴 MP4 / M3U8 或网页播放链接',
                            filled: true,
                            fillColor: const Color(0xFF182235),
                            border: OutlineInputBorder(
                              borderRadius: BorderRadius.circular(12),
                              borderSide: BorderSide.none,
                            ),
                          ),
                          onSubmitted: (_) => _load(player),
                        ),
                        const SizedBox(height: 10),
                        Row(
                          children: [
                            Expanded(
                              child: FilledButton.icon(
                                onPressed: _busy ? null : () => _load(player),
                                icon: const Icon(Icons.play_arrow),
                                label: const Text('播放'),
                              ),
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              child: OutlinedButton.icon(
                                onPressed: _session == null && !_webMode ? null : _togglePlayback,
                                icon: Icon(_playing ? Icons.pause : Icons.play_arrow),
                                label: Text(_playing ? '暂停' : '继续'),
                              ),
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              child: OutlinedButton.icon(
                                onPressed: _session == null && !_webMode ? null : () => _stop(player),
                                icon: const Icon(Icons.stop),
                                label: const Text('停止'),
                              ),
                            ),
                          ],
                        ),
                        const SizedBox(height: 8),
                        Align(
                          alignment: Alignment.centerLeft,
                          child: Text(
                            _status,
                            maxLines: 2,
                            overflow: TextOverflow.ellipsis,
                            style: const TextStyle(
                              color: Colors.white60,
                              fontSize: 12,
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),
                ],
              );
            },
          ),
        ),
      );
}
