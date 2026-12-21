import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';

import 'package:shared_preferences/shared_preferences.dart';

enum VideoTogetherRoomRole { host, member }

class VideoTogetherRoomState {
  const VideoTogetherRoomState({
    required this.roomName,
    required this.role,
    required this.memberCount,
    required this.status,
    this.error,
    this.videoUrl = '',
    this.currentTime = 0,
    this.paused = true,
    this.playbackRate = 1.0,
  });

  final String roomName;
  final VideoTogetherRoomRole role;
  final int memberCount;
  final String status;
  final String? error;
  final String videoUrl;
  final double currentTime;
  final bool paused;
  final double playbackRate;
}

class VideoTogetherRoomClient {
  static const _endpoint = 'wss://vt.panghair.com:5000/ws?language=zh-cn';
  static const _lastRoomKey = 'last_room_name';
  static const _lastRoleKey = 'last_room_role';

  final StreamController<VideoTogetherRoomState> _states =
      StreamController<VideoTogetherRoomState>.broadcast();

  WebSocket? _socket;
  Timer? _heartbeat;
  String _roomName = '';
  String _password = '';
  String _userId = '';
  VideoTogetherRoomRole? _role;
  int _memberCount = 0;
  String _videoUrl = '';
  double _currentTime = 0;
  bool _paused = true;
  double _playbackRate = 1.0;
  bool _disposed = false;
  Completer<void>? _joinCompleter;

  Stream<VideoTogetherRoomState> get states => _states.stream;

  static Future<Map<String, String>> loadLastRoom() async {
    final prefs = await SharedPreferences.getInstance();
    return {
      'name': prefs.getString(_lastRoomKey) ?? '',
      'role': prefs.getString(_lastRoleKey) ?? 'member',
    };
  }

  Future<void> connect({
    required String roomName,
    required String password,
    required VideoTogetherRoomRole role,
  }) async {
    await leave();
    _roomName = roomName.trim();
    _password = password;
    _role = role;
    _userId = '${DateTime.now().microsecondsSinceEpoch}-${Random.secure().nextInt(1 << 32)}';
    _memberCount = 0;
    _joinCompleter = Completer<void>();

    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(_lastRoomKey, _roomName);
    await prefs.setString(_lastRoleKey, role.name);

    _emit('正在连接房间服务器…');
    try {
      final socket = await WebSocket.connect(_endpoint)
          .timeout(const Duration(seconds: 12));
      if (_disposed || _role == null) {
        await socket.close();
        return;
      }
      _socket = socket;
      socket.listen(
        _handleMessage,
        onError: (Object error) {
          _emit('房间连接中断', error: error.toString());
          final pending = _joinCompleter;
          if (pending != null && !pending.isCompleted) {
            pending.completeError(StateError(error.toString()));
          }
        },
        onDone: () {
          _heartbeat?.cancel();
          _socket = null;
          final pending = _joinCompleter;
          if (pending != null && !pending.isCompleted) {
            pending.completeError(StateError('服务器关闭了连接'));
          }
          if (_role != null) _emit('房间连接已断开');
        },
        cancelOnError: false,
      );

      _emit(role == VideoTogetherRoomRole.member
          ? '正在验证房间并加入…'
          : '正在创建房间…');
      if (role == VideoTogetherRoomRole.member) {
        _send('/room/join', {
          'name': _roomName,
          'password': _password,
        });
      } else {
        _sendHostState();
      }

      await _joinCompleter!.future.timeout(
        const Duration(seconds: 12),
        onTimeout: () => throw TimeoutException('服务器未确认加入房间，请检查房间名称或网络'),
      );

      if (_socket == null || _role == null) {
        throw StateError('房间连接已断开');
      }
      if (role == VideoTogetherRoomRole.member) {
        _sendMemberStatus();
        _heartbeat = Timer.periodic(
          const Duration(seconds: 5),
          (_) {
            _sendMemberStatus();
            // Ask the server for a fresh RoomResponse as well as sending the
            // member heartbeat. The official server recalculates MemberCount
            // when handling /room/join, so this avoids relying only on
            // change-triggered broadcasts for the member count display.
            _send('/room/join', {
              'name': _roomName,
              'password': _password,
            });
          },
        );
      } else {
        _heartbeat = Timer.periodic(
          const Duration(seconds: 2),
          (_) => _sendHostState(),
        );
      }
      _emit('已成功加入房间');
    } catch (error) {
      _heartbeat?.cancel();
      _heartbeat = null;
      final failedSocket = _socket;
      _socket = null;
      _emit('加入房间失败', error: error.toString());
      _role = null;
      if (failedSocket != null) {
        try {
          await failedSocket.close(WebSocketStatus.normalClosure, 'join failed');
        } catch (_) {
          // Ignore cleanup errors; preserve the original connection error.
        }
      }
    } finally {
      _joinCompleter = null;
    }
  }

  void _send(String method, Map<String, Object?> data) {
    final socket = _socket;
    if (socket == null) return;
    socket.add(jsonEncode({'method': method, 'data': data}));
  }

  void updatePlayback({
    required String url,
    required double currentTime,
    required bool paused,
    double playbackRate = 1.0,
  }) {
    final shouldSendImmediately = _videoUrl != url || _paused != paused;
    _videoUrl = url;
    _currentTime = currentTime.isFinite && currentTime > 0 ? currentTime : 0;
    _paused = paused;
    _playbackRate = playbackRate.isFinite && playbackRate >= 0.25 && playbackRate <= 4
        ? playbackRate
        : 1.0;
    if (_role == VideoTogetherRoomRole.host && shouldSendImmediately) {
      _sendHostState();
    }
  }

  void _sendHostState() {
    if (_role != VideoTogetherRoomRole.host) return;
    final now = DateTime.now().millisecondsSinceEpoch / 1000.0;
    _send('/room/update', {
      'tempUser': _userId,
      'password': _password,
      'name': _roomName,
      'playbackRate': _playbackRate,
      'currentTime': _currentTime,
      'paused': _paused,
      'url': _videoUrl,
      'lastUpdateClientTime': now,
      'duration': 0.0,
      'protected': _password.isNotEmpty,
      'videoTitle': 'VideoTogether',
      'sendLocalTimestamp': now,
      'm3u8Url': _videoUrl.toLowerCase().split('?').first.endsWith('.m3u8')
          ? _videoUrl
          : '',
    });
  }

  void _sendMemberStatus() {
    if (_role != VideoTogetherRoomRole.member) return;
    final now = DateTime.now().millisecondsSinceEpoch / 1000.0;
    _send('/room/update_member', {
      'password': _password,
      'roomName': _roomName,
      'sendLocalTimestamp': now,
      'userId': _userId,
      'isLoadding': false,
      'currentUrl': _videoUrl,
    });
  }

  void _handleMessage(dynamic raw) {
    // The Go WebSocket writer may batch multiple queued JSON messages into
    // one WebSocket frame, separated by newline characters.
    // Decode each message independently so a batch is not discarded.
    final frame = raw as String;
    for (final line in frame.split('\n')) {
      final message = line.trim();
      if (message.isEmpty) continue;
      _handleSingleMessage(message);
    }
  }

  void _handleSingleMessage(String raw) {
    try {
      final decoded = jsonDecode(raw);
      if (decoded is! Map<String, dynamic>) return;
      final method = decoded['method']?.toString() ?? '';
      final error = decoded['errorMessage'];
      if (error != null && error.toString().isNotEmpty) {
        final message = error.toString();
        _emit('加入房间失败', error: message);
        final pending = _joinCompleter;
        if (pending != null && !pending.isCompleted) {
          pending.completeError(StateError(message));
        }
        return;
      }

      final data = decoded['data'];
      if (data is! Map<String, dynamic>) return;

      // The official Go server embeds *Room in RoomResponse. Go's JSON
      // encoder flattens embedded struct fields, so memberCount/name are
      // directly under data; there is no data.room object.
      // Keep support for a nested room object for compatible server forks.
      final nestedRoom = data['room'];
      final room = nestedRoom is Map<String, dynamic> ? nestedRoom : data;

      final confirmedMethod = _role == VideoTogetherRoomRole.member
          ? '/room/join'
          : '/room/update';
      final roomUrl = room['url'];
      if (roomUrl is String) _videoUrl = roomUrl;
      final roomPosition = room['currentTime'];
      if (roomPosition is num && roomPosition.isFinite) {
        _currentTime = roomPosition.toDouble().clamp(0, 1.0e12);
      }
      final roomPaused = room['paused'];
      if (roomPaused is bool) _paused = roomPaused;
      final roomRate = room['playbackRate'];
      if (roomRate is num && roomRate.isFinite) {
        _playbackRate = roomRate.toDouble().clamp(0.25, 4.0);
      }

      if (method == confirmedMethod) {
        final count = room['memberCount'];
        if (count is num) _memberCount = count.toInt();
        final pending = _joinCompleter;
        if (pending != null && !pending.isCompleted) pending.complete();
        _emit('已成功加入房间');
        return;
      }

      if (method == '/room/update_member' || method == '/room/update') {
        final count = room['memberCount'];
        if (count is num) _memberCount = count.toInt();
        _emit('房间人数已更新');
      }
    } catch (_) {
      // Ignore unrelated or malformed room-service messages.
    }
  }

  void _emit(String status, {String? error}) {
    if (_disposed || _roomName.isEmpty) return;
    _states.add(VideoTogetherRoomState(
      roomName: _roomName,
      role: _role ?? VideoTogetherRoomRole.member,
      memberCount: _memberCount,
      status: status,
      error: error,
      videoUrl: _videoUrl,
      currentTime: _currentTime,
      paused: _paused,
      playbackRate: _playbackRate,
    ));
  }

  Future<void> leave() async {
    _heartbeat?.cancel();
    _heartbeat = null;
    final socket = _socket;
    _socket = null;
    _role = null;
    if (socket != null) {
      await socket.close(WebSocketStatus.normalClosure, 'leave room');
    }
    _roomName = '';
    _password = '';
    _memberCount = 0;
    _videoUrl = '';
    _currentTime = 0;
    _paused = true;
    _playbackRate = 1.0;
  }

  Future<void> dispose() async {
    _disposed = true;
    await leave();
    await _states.close();
  }
}
