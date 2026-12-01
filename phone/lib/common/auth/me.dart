/// GET /api/me 응답. 계정 메뉴에 보여 주고, 첫 로그인 흐름 중 어디부터 보여 줄지 정한다.
class Me {
  const Me({
    required this.name,
    required this.employeeNo,
    this.mustChangePassword = false,
    this.consentAgreed = false,
    this.watchNodeId,
    this.birthYear,
    this.managedZoneId,
    this.managedZoneName,
    this.consentAgreedAt,
  });

  /// 서버 응답의 `data`로 만든다.
  factory Me.fromJson(dynamic data) {
    final json = data as Map<String, dynamic>;
    return Me(
      name: json['name'] as String,
      employeeNo: json['employeeNo'] as String,
      mustChangePassword: json['mustChangePassword'] as bool? ?? false,
      consentAgreed: json['consentAgreed'] as bool? ?? false,
      watchNodeId: json['watchNodeId'] as String?,
      birthYear: (json['birthYear'] as num?)?.toInt(),
      managedZoneId: (json['managedZoneId'] as num?)?.toInt(),
      managedZoneName: json['managedZoneName'] as String?,
      consentAgreedAt: json['consentAgreedAt'] is String ? DateTime.parse(json['consentAgreedAt'] as String).toLocal() : null,
    );
  }

  final String name;

  /// 사번.
  final String employeeNo;

  /// 첫 로그인의 임시 비밀번호를 아직 바꾸지 않았는지.
  final bool mustChangePassword;

  /// 생체 정보 수집에 동의했는지. 작업자만 쓴다.
  final bool consentAgreed;

  /// 계정에 등록한 워치의 노드 id. 등록 전이면 null이다.
  final String? watchNodeId;

  /// 출생연도(7단계). 작업자 '내 정보'의 나이 표시에 쓴다. 없으면 null이다.
  final int? birthYear;

  /// 관리자의 담당 구역 번호와 이름(7단계). 담당 구역이 없거나 작업자면 null이다.
  final int? managedZoneId;
  final String? managedZoneName;

  /// 마지막으로 수집에 동의한 시각(14단계 개인정보 화면, 폰 현지 시각). 동의한 적이 없거나 옛 서버면 null이다.
  /// 철회해도 서버가 지우지 않으므로, 동의 여부는 [consentAgreed]로 본다.
  final DateTime? consentAgreedAt;
}
