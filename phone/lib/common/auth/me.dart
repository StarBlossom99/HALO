/// GET /api/me 응답. 계정 메뉴에 보여 준다.
class Me {
  const Me({required this.name, required this.employeeNo});

  /// 서버 응답의 `data`로 만든다.
  factory Me.fromJson(dynamic data) {
    final json = data as Map<String, dynamic>;
    return Me(name: json['name'] as String, employeeNo: json['employeeNo'] as String);
  }

  final String name;

  /// 사번.
  final String employeeNo;
}
