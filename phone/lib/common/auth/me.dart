/// GET /api/me 응답. 계정 메뉴에 보여 준다.
class Me {
  const Me({required this.name, required this.employeeNo, required this.zoneNames});

  /// 서버 응답의 `data`로 만든다.
  factory Me.fromJson(dynamic data) {
    final json = data as Map<String, dynamic>;
    final zones = json['zones'] as List<dynamic>;
    return Me(
      name: json['name'] as String,
      employeeNo: json['employeeNo'] as String,
      zoneNames: zones.map((zone) => (zone as Map<String, dynamic>)['name'] as String).toList(),
    );
  }

  final String name;

  /// 사번.
  final String employeeNo;

  /// 구역 이름. 작업자는 0~1개, 관리자는 담당 구역 전체다.
  final List<String> zoneNames;
}
