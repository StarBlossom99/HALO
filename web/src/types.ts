// 서버 관리자 API의 응답 형식과 화면 문구.
// 형식은 server의 record(ManagerService·ZoneService·ScheduleService·MeResponse)와 같고,
// 문구는 폰 관리자 화면(phone/lib/manager/manager_api.dart)과 같게 둔다. 서버가 값을 더하면 둘 다 고친다.

/** 상태 사유 코드(서버 ReasonCode). */
export type ReasonCode =
  | 'SOS'
  | 'VITAL_ANOMALY'
  | 'LOW_BATTERY'
  | 'OFF_WRIST'
  | 'WATCH_DISCONNECTED'
  | 'MEASUREMENT_POOR'
  | 'PHONE_OFFLINE';

/** 사유 코드별 화면 문구. 모르는 코드는 코드를 그대로 보여 준다(reasonLabel). */
export const REASON_LABELS: Record<ReasonCode, string> = {
  SOS: 'SOS 요청',
  VITAL_ANOMALY: '생체 이상',
  LOW_BATTERY: '워치 배터리 부족',
  OFF_WRIST: '워치 미착용',
  WATCH_DISCONNECTED: '워치 연결 끊김',
  MEASUREMENT_POOR: '측정 불량',
  PHONE_OFFLINE: '폰 연결 끊김',
};

/** 사유 문구. 서버가 먼저 새 사유를 더했으면 코드를 그대로 보여 준다. */
export function reasonLabel(code: string): string {
  return REASON_LABELS[code as ReasonCode] ?? code;
}

/** 기기 사유(배터리·미착용·연결 끊김·폰 끊김). 폰 manager_api.dart `Reason.isDevice`와 같다. */
const DEVICE_REASONS: readonly string[] = ['LOW_BATTERY', 'OFF_WRIST', 'WATCH_DISCONNECTED', 'PHONE_OFFLINE'];

/**
 * 관리자 화면에 '기기 확인'으로 보일지(C-9, 2026-11-26 팀 결정, 시안 v8 wstate). 열린 사유가 모두 기기 사유일 때다.
 * SOS·생체 이상·측정 불량이 하나라도 함께 열려 있으면 '경고'로 둔다(PR #191 리뷰). 화면에서만 나누는 표시이고 서버 상태는
 * 그대로 경고다. 폰 `WorkerSummary.deviceCheck`와 같다.
 */
export function isDeviceCheck(reasons: string[]): boolean {
  return reasons.length > 0 && reasons.every((r) => DEVICE_REASONS.includes(r));
}

/** 근무 단계(서버 WorkPhase). */
export type WorkPhase = 'BEFORE_WORK' | 'WORKING' | 'BREAK' | 'OFF_WORK';

/** 근무 단계 문구. 현황 칸 이름은 폰 시안 v8과 같다. */
export const PHASE_LABELS: Record<WorkPhase, string> = {
  BEFORE_WORK: '근무 전',
  WORKING: '작업 중',
  BREAK: '휴식 중',
  OFF_WORK: '종료',
};

/** 근무 중(휴식 포함)인지. 워치는 근무 중에만 값을 보내므로 근무 밖의 배터리는 지난 근무 값이다(2026-11-25). */
export function isOnDuty(phase: WorkPhase | null): boolean {
  return phase === 'WORKING' || phase === 'BREAK';
}

/** 알림 처리 상태(서버 Alert.AlertStatus). */
export type AlertStatus = 'OPEN' | 'ACKNOWLEDGED' | 'RESOLVED' | 'AUTO_CLEARED' | 'CANCELLED';

/** 알림 처리 상태 문구(폰 AlertState와 같음). */
export const ALERT_STATUS_LABELS: Record<AlertStatus, string> = {
  OPEN: '확인 필요',
  ACKNOWLEDGED: '대응 중',
  RESOLVED: '대응 완료',
  AUTO_CLEARED: '자동 해제',
  CANCELLED: '작업자 취소',
};

/** 더 처리할 수 없는 알림인지(대응 완료·자동 해제·작업자 취소). 서버도 이때 409를 준다. */
export function isClosed(status: AlertStatus): boolean {
  return status === 'RESOLVED' || status === 'AUTO_CLEARED' || status === 'CANCELLED';
}

/** 대응 완료 때 고르는 처리 결과(서버 Alert.ResolutionResult, V6). */
export type ResolutionResult = 'REST_CHECKED' | 'HANDED_OVER' | 'FALSE_ALARM';

/** 처리 결과 문구(폰 Resolution과 같음). */
export const RESOLUTION_LABELS: Record<ResolutionResult, string> = {
  REST_CHECKED: '휴식 후 상태 확인',
  HANDED_OVER: '추가 지원 인계',
  FALSE_ALARM: '오작동·잘못된 요청',
};

/** 로그인·갱신 응답(AuthDtos.TokenResponse). */
export interface TokenResponse {
  accessToken: string;
  refreshToken: string;
  userId: number;
  loginId: string;
  name: string;
  role: 'WORKER' | 'MANAGER';
}

/** GET /api/me 응답. 관리자는 담당 구역을 처음 보여 줄 구역으로 쓴다. */
export interface Me {
  name: string;
  employeeNo: string;
  mustChangePassword: boolean;
  consentAgreed: boolean;
  watchNodeId: string | null;
  birthYear: number | null;
  managedZoneId: number | null;
  managedZoneName: string | null;
}

/** 근무 구역(ZoneService.ZoneView). active가 거짓이면 작업자 설문에서 빠진 구역이다. */
export interface Zone {
  zoneId: number;
  zoneName: string;
  sortOrder: number;
  active: boolean;
}

/** GET /api/manager/dashboard 응답(현황 숫자). zoneId를 주면 그 구역에서 근무 중인 작업자만 센다. */
export interface Dashboard {
  serverTime: string;
  totalWorkers: number;
  phaseCounts: Partial<Record<WorkPhase, number>>;
  onDuty: number;
  normal: number;
  warning: number;
  deviceIssue: number;
  watchDisconnected: number;
  offWrist: number;
  lowBattery: number;
  openAlerts: number;
  acknowledgedAlerts: number;
  reviewNeededWorkers: number;
}

/** 작업자 한 명의 현재 모습(ManagerService.WorkerView). 시각은 모두 UTC ISO-8601 문자열이다. */
export interface Worker {
  userId: number;
  name: string;
  employeeNo: string;
  birthYear: number | null;
  status: 'NORMAL' | 'WARNING' | null;
  reasons: string[];
  statusChangedAt: string | null;
  phase: WorkPhase | null;
  phaseChangedAt: string | null;
  lastHeartbeatAt: string | null;
  watchConnected: boolean | null;
  watchBattery: number | null;
  watchCharging: boolean | null;
  watchBatteryAt: string | null;
  watchLastReceivedAt: string | null;
  zoneId: number | null;
  zoneName: string | null;
  shiftStartedAt: string | null;
}

/** 알림 한 건(ManagerService.AlertView). urgent는 SOS 여부, 위도·경도는 SOS를 누른 때의 위치다. */
export interface Alert {
  alertId: number;
  userId: number;
  workerName: string;
  reasonCode: string;
  message: string | null;
  urgent: boolean;
  occurredAt: string | null;
  receivedAt: string;
  alertStatus: AlertStatus;
  acknowledgedAt: string | null;
  acknowledgedByName: string | null;
  resolvedAt: string | null;
  resolvedByName: string | null;
  resolutionResult: ResolutionResult | null;
  resolutionNote: string | null;
  latitude: number | null;
  longitude: number | null;
  cancelledAt: string | null;
}

/** 알림 목록 한 쪽. nextCursor가 null이면 마지막 쪽이다. */
export interface AlertPage {
  items: Alert[];
  nextCursor: number | null;
}

/** 근무 기록 한 줄(ManagerService.ShiftView). endedAt이 null이면 진행 중이거나 종료 보고를 못 받은 근무다. */
export interface Shift {
  shiftId: number;
  userId: number;
  workerName: string;
  employeeNo: string;
  zoneId: number | null;
  zoneName: string | null;
  startedAt: string;
  endedAt: string | null;
  breakSeconds: number;
}

/** 근무 기록 한 쪽(page는 0부터). */
export interface ShiftPage {
  items: Shift[];
  page: number;
  size: number;
  hasNext: boolean;
}

/** 관리자 시간표 한 줄(ScheduleService.ManagerScheduleView). zoneId가 null이면 전체 값이다. */
export interface Schedule {
  scheduleId: number;
  workDate: string;
  zoneId: number | null;
  workMinutes: number;
  breakMinutes: number;
  createdBy: number | null;
  createdByName: string | null;
  createdAt: string;
}

/** 시간표 입력 범위(서버 ScheduleService와 같음): 작업 30~110분 10분 단위, 휴식 10~30분 5분 단위(C-10, 2026-11-26). */
export const SCHEDULE_RULES = {
  minWork: 30,
  maxWork: 110,
  workStep: 10,
  minBreak: 10,
  maxBreak: 30,
  breakStep: 5,
} as const;

/** 서버 쪽 크기 최댓값(ManagerService.MAX_PAGE_SIZE). 넘게 달라고 해도 서버가 줄인다. */
export const MAX_PAGE_SIZE = 200;
