import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../common/api/api_client.dart';
import '../common/auth/account_setup.dart';
import '../common/auth/me.dart';
import '../common/character/halo_character.dart';
import '../common/config/app_config.dart';
import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import '../common/ui/ss.dart';
import '../common/watch/watch_link.dart';
import 'work_controller.dart';

// 작업자 화면의 바닥 시트(시안 v8 sheetHtml의 작업자 몫, 2026-11-17).
//
// - 내 데이터는 어디에 있나요?(privacy): 14단계 개인정보 화면. 보존 기간과 '서버로 보냄' 목록은 동의서(V10)와 guide.md 표대로다.
// - 수집 동의 관리·철회 확인(consentManage, withdrawConfirm): 14단계 2차 동의 철회. 네이티브(`StatusEngine.withdrawConsent`)가
//   서버에 철회를 보내고 이 폰의 생체 데이터를 지운다. 지우는 것·남기는 것은 docs/guide.md "동의 철회".
// - 기준선 학습(baseline): 13단계. 판정 가능한 휴식 수는 네이티브 분석기가 센 값이다(상태 엔진 상태의 `analysis`).

/// 기준선 학습에 필요한 판정 가능한 휴식 수. 네이티브 분석기가 보낸 값(`RecoverySettings.learningRests`)을 쓰고, 아직 모르면
/// 임시 12번(2026-11-16 팀 결정)이다.
int get baselineLearnRests => WorkController.instance.state.learningRests ?? 12;

/// 기준선 학습 중인지. 판정 가능한 휴식이 다 쌓이고 개인 기준선까지 학습해야 끝난다(PR #132 리뷰: 휴식 수만 보면 기준선 학습이
/// 실패해도 '완료'로 보였다).
bool baselineLearning() => !WorkController.instance.state.baselineReady;

/// 판정 가능한 휴식 수. 네이티브 분석기(13단계 `AnalysisRunner`)가 센 값을 상태 엔진 상태로 받는다. 아직 모르면 0이다.
int baselineRestCount() => WorkController.instance.state.learnedRests ?? 0;

/// 마지막 동의 시각(서버 `GET /api/me`의 `consentAgreedAt`). 시트를 열 때마다 읽고, 읽지 못하거나 동의한 적이 없으면 null이다.
Future<DateTime?> _loadConsentAt() async {
  try {
    return (await ApiClient.instance.get('/api/me', Me.fromJson)).consentAgreedAt;
  } catch (_) {
    return null;
  }
}

/// '11월 3일'.
String _dayKo(DateTime at) => '${at.month}월 ${at.day}일';

/// 동의 시각을 읽는 동안·읽은 뒤의 값을 그린다. [build]에 읽은 시각(없으면 null)과 다 읽었는지를 넘긴다.
Widget _withConsentAt(Future<DateTime?> at, Widget Function(DateTime? at, bool done) build) => FutureBuilder<DateTime?>(
      future: at,
      builder: (_, snap) => build(snap.data, snap.connectionState == ConnectionState.done),
    );

/// '내 데이터는 어디에 있나요?' 시트. [consentText]는 '동의함'·'다시 동의 필요'처럼 지금 동의 상태이고,
/// 동의한 상태면 서버의 마지막 동의 시각을 붙여 '11월 3일 동의함'으로 보인다(14단계, 시안 v9).
Future<void> showPrivacySheet(BuildContext context, {required String consentText}) {
  final agreed = WorkController.instance.state.consent;
  final consentAt = agreed ? _loadConsentAt() : Future<DateTime?>.value();
  return showSsSheet<void>(
    context,
    title: '내 데이터는 어디에 있나요?',
    builder: (sheet) => Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const SizedBox(height: 4),
        SsCard(
          flat: true,
          padding: const EdgeInsets.symmetric(horizontal: 16),
          child: _withConsentAt(
            consentAt,
            (at, _) => SsKv('수집 동의', agreed && at != null ? '${_dayKo(at)} $consentText' : consentText),
          ),
        ),
        const _SheetSection(pill: SsPill('이 폰에만', tone: SsTone.ok), text: '서버로 보내지 않아요'),
        const SsCard(
          flat: true,
          padding: EdgeInsets.symmetric(horizontal: 16),
          child: SsKvList([
            SsKv('심박·박동 간격·맥파 원본·피부 온도·움직임', '3일 뒤 자동 삭제'),
            SsKv('1분 요약·개인 기준선·판정 근거·근무·휴게 시각', '철회·앱 삭제·과제 종료 때 삭제'),
            SsKv('근무 시작 설문 답변·반응 검사 결과', '철회·앱 삭제·과제 종료 때 삭제'),
          ]),
        ),
        const _SheetSection(pill: SsPill('서버로 보냄', tone: SsTone.brand), text: '관리자가 볼 수 있어요'),
        const SsCard(
          flat: true,
          padding: EdgeInsets.symmetric(horizontal: 16),
          child: SsKvList([
            SsKv('상태(정상/경고)와 알림 사유', ''),
            SsKv('근무 단계, 근무 기록(구역·시작·종료·휴게 합계)', ''),
            SsKv('워치 착용·배터리·충전, 마지막으로 받은 시각', ''),
            SsKv('알림 기록(발생·확인·처리 시각, 처리 결과·메모)', ''),
            SsKv('SOS를 누른 때의 위치(위도·경도)', ''),
            SsKv('계정 정보(이름·사번·아이디·전화번호·출생연도)', ''),
            SsKv('등록한 워치 식별값, 알림용 기기 토큰', ''),
          ]),
        ),
        Text(
          '서버로 보낸 정보는 과제가 끝나면(최종 시연 뒤) 모두 지워요. 심박 같은 측정값은 이 폰을 떠나지 않아요.'
          // 시연판에는 CSV 내보내기 메뉴가 없으므로 그 안내도 뺀다(C-16).
          '${AppConfig.demoBuild ? '' : " 'CSV 내보내기'를 누를 때만 이 폰의 Download 폴더에 파일로 저장돼요."}',
          style: AppTextStyles.caption,
        ),
        const SizedBox(height: 20),
        SsButton(
          '수집 동의 관리',
          kind: SsButtonKind.line,
          onPressed: () {
            Navigator.of(sheet).pop();
            showConsentManageSheet(context, consentText: consentText);
          },
        ),
        const SizedBox(height: 10),
        SsButton('알겠어요', onPressed: () => Navigator.of(sheet).pop()),
      ],
    ),
  );
}

/// '수집 동의 관리' 시트(14단계 동의 철회). 동의한 상태면 철회 버튼을, 철회했거나 동의서가 바뀌어 동의가 없으면 '다시 동의하기'를 보인다.
Future<void> showConsentManageSheet(BuildContext context, {required String consentText}) {
  final agreed = WorkController.instance.state.consent;
  // 최근 동의일. 철회해도 서버가 마지막 동의 시각을 지우지 않으므로 철회한 뒤에도 보인다.
  final consentAt = _loadConsentAt();
  // 철회 처리 중(서버 호출·폰 기록 지우기)인지. 그동안 버튼을 막고 돌림표를 보인다.
  var withdrawing = false;
  // 철회하지 못한 이유. 토스트(SnackBar)는 이 시트 뒤에 그려져 보이지 않으므로 시트 안 경고 상자로 보인다.
  String? problem;
  return showSsSheet<void>(
    context,
    title: '수집 동의 관리',
    builder: (sheet) => StatefulBuilder(
      builder: (sheet, setSheetState) => Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text('개인정보·민감정보 수집 동의를 확인하고 철회할 수 있어요.', style: AppTextStyles.caption),
          const SizedBox(height: 16),
          SsCard(
            flat: true,
            padding: const EdgeInsets.symmetric(horizontal: 16),
            child: SsKvList([
              SsKv('동의 상태', consentText),
              // 읽는 동안은 '…', 동의한 적이 없거나 서버에 닿지 못했거나 옛 서버(값 없음)면 '-'. '없음'은 동의한 적 없는 것처럼 읽혀 쓰지 않는다.
              _withConsentAt(consentAt, (at, done) => SsKv('최근 동의일', at != null ? _dayKo(at) : (done ? '-' : '…'))),
            ]),
          ),
          Padding(
            padding: EdgeInsets.fromLTRB(4, 2, 0, 14),
            child: Text(
              '• 철회하면 생체정보 수집과 안전 모니터링을 중단해요.\n'
              '• 이 폰의 측정값·개인 기준·판정 기록과 건강 설문·반응 검사를 바로 삭제해요.\n'
              '• 다시 동의하기 전에는 근무를 시작할 수 없어요.\n'
              '• 근무 중에는 근무를 종료한 뒤 철회해요.',
              style: TextStyle(fontSize: 14, height: 1.8, color: AppColors.sub),
            ),
          ),
          if (problem != null) SsAlertBox(icon: Icons.error_outline, child: Text(problem!)),
          if (agreed)
            SsButton(
              '동의 철회',
              kind: SsButtonKind.withdraw,
              busy: withdrawing,
              onPressed: () async {
                if (!await _confirmWithdraw(sheet) || !sheet.mounted) return;
                setSheetState(() {
                  withdrawing = true;
                  problem = null;
                });
                final failure = await _withdrawConsent();
                if (!sheet.mounted) return;
                if (failure != null) {
                  setSheetState(() {
                    withdrawing = false;
                    problem = failure;
                  });
                  return;
                }
                Navigator.of(sheet).pop();
                if (context.mounted) {
                  // 시연판에는 CSV 내보내기가 없으므로 Download 폴더 안내를 뺀다(C-16).
                  ssToast(
                    context,
                    AppConfig.demoBuild
                        ? '동의를 철회하고 이 폰의 기록을 지웠어요.'
                        : "동의를 철회하고 이 폰의 기록을 지웠어요. 'CSV 내보내기'로 Download 폴더에 저장한 파일이 있으면 직접 지워 주세요.",
                  );
                }
              },
            )
          else
            SsButton(
              '다시 동의하기',
              onPressed: () {
                Navigator.of(sheet).pop();
                if (context.mounted) goToNextSetupScreen(context);
              },
            ),
          const SizedBox(height: 10),
          SsButton('닫기', kind: SsButtonKind.ghost, onPressed: withdrawing ? null : () => Navigator.of(sheet).pop()),
        ],
      ),
    ),
  );
}

/// 철회 확인 시트. 지우는 것·남는 것과 되돌릴 수 없다는 것을 알린다. 철회를 누르면 참.
Future<bool> _confirmWithdraw(BuildContext context) => confirmSsSheet(
      context,
      title: '동의를 철회할까요?',
      message: '이 폰에 있는 측정값, 1분 요약, 개인 기준선, 판정 기록, 근무·휴게 시각, 건강 설문, 반응 검사 기록을 바로 지워요. '
          '지운 기록은 되돌릴 수 없고, 다시 동의하면 개인 기준선 학습을 처음부터 다시 해요.\n\n'
          '서버의 계정·근무 기록·알림 기록은 남아요.'
          // 시연판에는 CSV 내보내기가 없으므로 그 안내를 뺀다(C-16).
          '${AppConfig.demoBuild ? '' : " 'CSV 내보내기'로 Download 폴더에 저장한 파일은 앱이 지우지 못하니 직접 지워 주세요."}',
      confirm: '철회하기',
      confirmKind: SsButtonKind.withdraw,
    );

/// 네이티브에 철회를 맡기고(서버 철회 → 이 폰의 기록 삭제) 결과 문구를 돌려준다. 되면 null.
///
/// 네이티브가 동의를 거짓으로 바꾼 뒤 기록을 지우는 동안 작업자 화면이 동의 화면으로 가지 않게 [AccountSetup.withdrawing]을 올려 둔다.
/// 끝나면 서버 값으로 첫 로그인 상태 복사본을 맞춘다. 서버는 철회했는데 폰 지우기가 실패한 경우에도 복사본이 서버와 같아진다.
Future<String?> _withdrawConsent() async {
  final setup = AccountSetup.instance;
  setup.withdrawing = true;
  try {
    final problem = await WatchLink.instance.withdrawConsent();
    if (problem == null) await setup.markConsentWithdrawn();
    try {
      await setup.refresh();
    } on ApiException {
      // 세션이 끝났으면(401) RoleShell이 로그인 화면으로 보낸다. 복사본은 위에서 이미 맞췄다.
    }
    await WorkController.instance.refresh();
    // 응답을 잃었지만 위에서 서버에 물어 철회된 것을 알았으면 네이티브가 이미 지웠다. 지우기까지 끝났는지 묻고 그 결과를 쓴다.
    if (problem != null && !setup.consentAgreed) return await WatchLink.instance.finishPendingWithdraw();
    return problem;
  } on PlatformException catch (e) {
    return '철회하지 못했어요: ${e.message ?? e.code}';
  } on MissingPluginException {
    // 네이티브가 없는 위젯 테스트.
    return '이 기기에서는 철회할 수 없어요';
  } finally {
    setup.withdrawing = false;
  }
}

/// 기준선 학습 시트(시안 baseline). 판정 가능한 휴식 수와 학습 단계.
Future<void> showBaselineSheet(BuildContext context) {
  final count = baselineRestCount();
  final learning = baselineLearning();
  return showSsSheet<void>(
    context,
    title: '쓸수록 나에게 맞춰져요',
    builder: (sheet) => Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Text(
          '판정할 수 있는 휴식이 $baselineLearnRests번 쌓이면 내 몸 기준으로 회복을 판정해요. 그전(학습 중)에는 회복 판정을 '
          '기록만 하고, 최소 안전선·맥박 신호 소실·SOS·기기 상태만 알려요.',
          style: AppTextStyles.caption,
        ),
        const SizedBox(height: 16),
        SsCard(
          flat: true,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(learning ? '기준선 학습 중' : '학습 끝',
                        style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: AppColors.ink)),
                  ),
                  Text('${count.clamp(0, baselineLearnRests)} / $baselineLearnRests번',
                      style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: AppColors.brand)),
                ],
              ),
              const SizedBox(height: 10),
              ClipRRect(
                borderRadius: BorderRadius.circular(6),
                child: LinearProgressIndicator(
                  value: (count / baselineLearnRests).clamp(0.0, 1.0),
                  minHeight: 12,
                  color: AppColors.brand,
                  backgroundColor: AppColors.line,
                ),
              ),
              const SizedBox(height: 6),
              SsSteps(
                labels: ['시작\n0번', '절반\n${baselineLearnRests ~/ 2}번', '학습 끝\n$baselineLearnRests번'],
                reached: count >= baselineLearnRests ? 2 : (count >= baselineLearnRests / 2 ? 1 : 0),
              ),
            ],
          ),
        ),
        Text(
          '휴식 미확인·신호 보류·부하 미달인 휴식은 세지 않고, 기본 안전 감시 알림이 난 근무의 휴식도 빼요. '
          '$baselineLearnRests번은 임시 값이에요.',
          style: AppTextStyles.caption,
        ),
        const SizedBox(height: 16),
        SsButton('확인', onPressed: () => Navigator.of(sheet).pop()),
      ],
    ),
  );
}

/// 시트 안 단락 머리(.sec + 알약).
class _SheetSection extends StatelessWidget {
  const _SheetSection({required this.pill, required this.text});

  final Widget pill;
  final String text;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.fromLTRB(4, 6, 4, 8),
      child: Row(children: [pill, const SizedBox(width: 6), Text(text, style: AppTextStyles.section)]),
    );
  }
}

/// '내 정보' → 캐릭터 고르기(2026-12-07). 누르면 바로 바뀌고 이 폰에만 저장된다. 아래에 고른 캐릭터의 회복 상태 4가지를 보여 준다.
Future<void> showCharacterSheet(BuildContext context) {
  return showSsSheet<void>(
    context,
    title: '캐릭터 고르기',
    builder: (sheet) => ValueListenableBuilder<HaloCharacter>(
      valueListenable: CharacterStore.instance,
      builder: (context, current, _) => Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text('내 기록의 휴식별 회복에 이 캐릭터가 나와요. 고른 캐릭터는 이 폰에만 저장돼요.', style: AppTextStyles.caption),
          const SizedBox(height: 16),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            alignment: WrapAlignment.center,
            children: [
              for (final c in HaloCharacter.values)
                CharacterTile(character: c, selected: c == current, onTap: () => CharacterStore.instance.choose(c)),
            ],
          ),
          const SizedBox(height: 16),
          SsCard(
            flat: true,
            child: Row(
              children: [
                for (final (mood, label) in const [
                  (CharacterMood.ok, '잘 회복함'),
                  (CharacterMood.slow, '회복 느림'),
                  (CharacterMood.hold, '판정 못 함'),
                  (CharacterMood.learning, '익히는 중'),
                ])
                  Expanded(
                    child: Column(
                      children: [
                        Image.asset(characterAsset(current, mood), width: 52, height: 52, excludeFromSemantics: true),
                        const SizedBox(height: 4),
                        Text(label, style: AppTextStyles.caption, textAlign: TextAlign.center),
                      ],
                    ),
                  ),
              ],
            ),
          ),
          const SizedBox(height: 16),
          SsButton('확인', onPressed: () => Navigator.of(sheet).pop()),
        ],
      ),
    ),
  );
}

/// 캐릭터 고르기 칸 하나. 고른 칸은 파란 테두리.
class CharacterTile extends StatelessWidget {
  const CharacterTile({super.key, required this.character, required this.selected, required this.onTap});

  final HaloCharacter character;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return Semantics(
      button: true,
      selected: selected,
      label: character.label,
      child: Material(
        color: selected ? AppColors.brandSoft : Colors.transparent,
        borderRadius: BorderRadius.circular(16),
        child: InkWell(
          borderRadius: BorderRadius.circular(16),
          onTap: onTap,
          child: Container(
            width: 96,
            padding: const EdgeInsets.fromLTRB(6, 10, 6, 8),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(16),
              border: Border.all(color: selected ? AppColors.brand : AppColors.line, width: selected ? 2 : 1.5),
            ),
            child: Column(
              children: [
                Image.asset(characterAsset(character, CharacterMood.ok), width: 56, height: 56, excludeFromSemantics: true),
                const SizedBox(height: 6),
                Text(
                  character.label,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(fontSize: 13, fontWeight: selected ? FontWeight.w700 : FontWeight.w500, color: AppColors.ink),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
