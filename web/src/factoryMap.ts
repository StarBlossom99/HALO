// 현장 현황 지도(HALO 시안, 2026-11-25) 설정: 공장 배치도 그림 속 A~D동의 위치와, 서버 구역을 그 동에 잇는 규칙.
// - 서버·DB에는 지도 정보를 두지 않는다(팀 결정: 웹 설정 파일로 잇는다). 구역은 관리자가 더하거나 이름을 바꿀 수 있으므로,
//   그림에 없는 구역은 지도 아래 카드로 보여 준다.
// - 그림은 시연용 배치도이고, 핀 자리는 실제 작업 위치가 아니다(서버는 작업자의 구역만 안다).
// - 좌표는 모두 그림 원본 크기(1376 × 768 px) 기준이다. 값은 시안 HTML의 imageViews·buildingCenters 그대로다.
// - 떠오른 동의 컬러 그림은 zoneArtwork.tsx가 그린다. 그 그림의 viewBox가 여기 crop 크기와 같아야 핀이 제자리에 놓인다.

/** 그림 속 동. */
export type BuildingKey = 'A' | 'B' | 'C' | 'D';

/** 그림 원본 크기(px). */
export const MAP_WIDTH = 1376;
export const MAP_HEIGHT = 768;

export interface Building {
  /** 전체 배치도에서 동 표시를 놓을 자리(그림 너비·높이에 대한 %). */
  center: [number, number];
  /** 동을 고르면 떠오르게 보여 줄 그림 영역 [left, top, right, bottom](px). */
  crop: [number, number, number, number];
  /** 작업자 핀 자리(px). 자리보다 사람이 많으면 넘치는 사람은 아래 목록에만 보인다. */
  pins: [number, number][];
}

export const BUILDINGS: Record<BuildingKey, Building> = {
  A: {
    center: [29, 41],
    crop: [100, 88, 690, 510],
    pins: [[196, 367], [248, 345], [305, 366], [346, 304], [399, 310], [444, 270], [478, 208], [527, 220], [544, 267], [595, 233], [437, 342]],
  },
  B: {
    center: [66, 28],
    crop: [635, 48, 1320, 410],
    pins: [[693, 220], [751, 215], [789, 249], [799, 143], [855, 180], [914, 194], [889, 273], [951, 254], [996, 294], [1065, 317], [1179, 306]],
  },
  C: {
    center: [47, 48],
    crop: [435, 246, 1045, 554],
    pins: [[503, 421], [558, 396], [610, 412], [604, 354], [659, 334], [708, 308], [672, 376], [734, 353], [785, 320], [877, 369]],
  },
  D: {
    center: [65, 63],
    crop: [556, 335, 1182, 700],
    pins: [[650, 505], [699, 528], [746, 494], [767, 415], [814, 405], [858, 447], [797, 519], [855, 502], [906, 544], [980, 513], [1060, 465]],
  },
};

/**
 * 구역 이름을 동에 직접 잇는 표. 이름이 'A동'~'D동'으로 시작하지 않는 구역을 그림에 올리려면 여기에 적는다.
 * 예: { '프레스 공정': 'A' }. 이름을 바꾸면 이 표도 고친다.
 */
export const ZONE_BUILDING_OVERRIDES: Record<string, BuildingKey> = {};

/** 구역이 그림의 어느 동인지. 표에 있으면 그 동, 이름이 'A동'~'D동'으로 시작하면 그 동, 아니면 null(지도 아래 카드). */
export function buildingOfZone(zoneName: string): BuildingKey | null {
  if (Object.hasOwn(ZONE_BUILDING_OVERRIDES, zoneName)) return ZONE_BUILDING_OVERRIDES[zoneName];
  const match = /^\s*([A-D])\s*동/.exec(zoneName);
  return match ? (match[1] as BuildingKey) : null;
}

/** 탭에 쓸 짧은 이름. 'A동 상차' → { code: 'A동', rest: '상차' }. 동에 잇지 않은 구역은 이름 전체가 code다. */
export function zoneTabLabel(zoneName: string): { code: string; rest: string } {
  const match = /^\s*([A-D]\s*동)[\s·]*(.*)$/.exec(zoneName);
  return match ? { code: match[1].replace(/\s+/g, ''), rest: match[2].trim() } : { code: zoneName, rest: '' };
}
