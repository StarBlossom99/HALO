import 'dart:convert';

import 'package:flutter/services.dart';

import '../common/api/api_client.dart';
import '../common/watch/watch_link.dart';

/// 근무 시작 설문에서 고르는 근무 구역 하나(`GET /api/zones` 항목).
class WorkZone {
  const WorkZone(this.id, this.name);

  final int id;
  final String name;

  factory WorkZone.fromJson(Map<String, dynamic> json) =>
      WorkZone((json['zoneId'] as num).toInt(), json['zoneName'] as String);

  Map<String, Object?> toJson() => {'zoneId': id, 'zoneName': name};
}

/// 구역 목록과 그 출처. [fromCache]가 참이면 서버에 닿지 못해 마지막으로 받아 둔 목록이다.
class WorkZoneList {
  const WorkZoneList(this.zones, {required this.fromCache});

  final List<WorkZone> zones;
  final bool fromCache;
}

/// 사용 중인 근무 구역을 읽는다(7단계). 서버(`GET /api/zones`)에서 받으면 네이티브 캐시에 저장하고, 서버에 닿지 못하면
/// 마지막으로 받아 둔 목록을 쓴다(guide.md "서버 API": 폰은 오프라인에서도 설문 블록을 보여 준다). 둘 다 없으면 빈 목록이다.
Future<WorkZoneList> loadWorkZones() async {
  try {
    final zones = await ApiClient.instance.get(
      '/api/zones',
      (data) => (data as List<dynamic>).cast<Map<String, dynamic>>().map(WorkZone.fromJson).toList(),
    );
    try {
      await WatchLink.instance.setZoneCache(jsonEncode(zones.map((z) => z.toJson()).toList()));
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트에서는 캐시하지 않는다.
    }
    return WorkZoneList(zones, fromCache: false);
  } on ApiException {
    return WorkZoneList(await _cachedZones(), fromCache: true);
  }
}

/// 네이티브 캐시의 구역 목록. 없거나 읽을 수 없으면 빈 목록이다.
Future<List<WorkZone>> _cachedZones() async {
  try {
    final json = await WatchLink.instance.zoneCache();
    if (json == null) return const [];
    return (jsonDecode(json) as List<dynamic>).cast<Map<String, dynamic>>().map(WorkZone.fromJson).toList();
  } on Exception {
    return const [];
  }
}
