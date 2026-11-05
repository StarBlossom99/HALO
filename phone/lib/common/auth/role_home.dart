import 'package:flutter/widgets.dart';

import '../../manager/manager_shell.dart';
import '../../worker/worker_shell.dart';

/// [role]에 맞는 첫 화면을 돌려준다. 모르는 역할이면 null이다.
///
/// 화면만 나누는 것이고 실제 권한은 서버가 토큰의 역할로 막는다.
Widget? homeForRole(String? role) {
  return switch (role) {
    'WORKER' => const WorkerShell(),
    'MANAGER' => const ManagerShell(),
    _ => null,
  };
}
