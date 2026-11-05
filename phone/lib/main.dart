import 'package:flutter/material.dart';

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
      home: const Scaffold(
        body: Center(child: Text('SAFE SHIFT')),
      ),
    );
  }
}
