import 'package:flutter/material.dart';
import 'common/debug/watch_debug_screen.dart';

void main() {
  runApp(const SafeShiftApp());
}

class SafeShiftApp extends StatelessWidget {
  const SafeShiftApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'SAFE SHIFT',
      theme: ThemeData(colorScheme: ColorScheme.fromSeed(seedColor: Colors.indigo)),
      // 1단계 동안 첫 화면은 워치 디버그 화면이다. 2단계에서 정식 화면으로 바꾼다.
      home: const WatchDebugScreen(),
    );
  }
}
