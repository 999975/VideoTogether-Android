import 'package:flutter/material.dart';
import 'package:yl_player/yl_player.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const VideoTogetherPlayerApp());
}

class VideoTogetherPlayerApp extends StatelessWidget {
  const VideoTogetherPlayerApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'VideoTogether Player',
      debugShowCheckedModeBanner: false,
      theme: ThemeData.dark(useMaterial3: true),
      home: const PlayerPage(),
    );
  }
}

class PlayerPage extends StatefulWidget {
  const PlayerPage({super.key});

  @override
  State<PlayerPage> createState() => _PlayerPageState();
}

class _PlayerPageState extends State<PlayerPage> {
  final TextEditingController _urlController = TextEditingController();
  YlPlayerController? _player;
  YlPlaybackSession? _session;
  String _message = '输入 MP4 或 HLS(m3u8) 视频直链';
  bool _loading = false;
  bool _playing = false;

  Future<void> _start() async {
    final raw = _urlController.text.trim();
    final uri = Uri.tryParse(raw);
    if (uri == null || (uri.scheme != 'http' && uri.scheme != 'https')) {
      setState(() => _message = '请输入有效的 http/https 视频地址');
      return;
    }
    setState(() {
      _loading = true;
      _message = '正在初始化播放器…';
    });
    try {
      final player = _player ??= await YlPlayerController.create(
        options: const YlPlayerOptions(
          decoderPolicy: YlDecoderPolicy.hardwarePreferred,
          audioPolicy: YlAudioPolicy.appManaged,
        ),
      );
      final source = YlNetworkSource(uri);
      final assessment = await player.assess(source);
      if (assessment.outcome == YlSourceAssessmentOutcome.incompatible) {
        throw YlPlayerException(assessment.rejection!);
      }
      final session = await player.load(source);
      if (!mounted) return;
      setState(() {
        _session = session;
        _playing = false;
        _message = '媒体已载入，等待解码器就绪…';
      });
      await session.ready;
      await session.play();
      await session.firstFrame;
      if (!mounted) return;
      setState(() {
        _playing = true;
        _message = '正在播放';
      });
    } catch (error) {
      if (mounted) setState(() => _message = '播放失败：$error');
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _togglePlayback() async {
    final session = _session;
    if (session == null) return;
    try {
      if (_playing) {
        await session.pause();
      } else {
        await session.play();
      }
      if (mounted) setState(() => _playing = !_playing);
    } catch (error) {
      if (mounted) setState(() => _message = '操作失败：$error');
    }
  }

  @override
  void dispose() {
    _urlController.dispose();
    _player?.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final player = _player;
    return Scaffold(
      appBar: AppBar(title: const Text('VideoTogether 播放器')),
      body: SafeArea(
        child: Column(
          children: [
            Expanded(
              child: Container(
                width: double.infinity,
                color: Colors.black,
                alignment: Alignment.center,
                child: player == null
                    ? const Text('等待播放')
                    : YlPlayerView(
                        controller: player,
                        placeholder: const Center(
                          child: CircularProgressIndicator(),
                        ),
                      ),
              ),
            ),
            Padding(
              padding: const EdgeInsets.all(12),
              child: Column(
                children: [
                  TextField(
                    controller: _urlController,
                    keyboardType: TextInputType.url,
                    decoration: const InputDecoration(
                      labelText: '视频直链',
                      hintText: 'https://example.com/video.m3u8',
                      border: OutlineInputBorder(),
                    ),
                  ),
                  const SizedBox(height: 8),
                  Row(
                    children: [
                      Expanded(
                        child: FilledButton(
                          onPressed: _loading ? null : _start,
                          child: Text(_loading ? '加载中…' : '播放'),
                        ),
                      ),
                      const SizedBox(width: 8),
                      FilledButton.tonal(
                        onPressed: _session == null ? null : _togglePlayback,
                        child: Text(_playing ? '暂停' : '继续'),
                      ),
                    ],
                  ),
                  const SizedBox(height: 8),
                  Align(
                    alignment: Alignment.centerLeft,
                    child: Text(_message),
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }
}
