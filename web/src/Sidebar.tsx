// 왼쪽 메뉴(HALO 디자인, 2026-11-25). 로고, 메뉴, 접기 버튼, 아래쪽 관리자 이름·담당 구역·로그아웃.
// - 넓은 화면에서는 가장자리 버튼으로 아이콘만 남게 접는다. 접은 상태는 이 브라우저에만 기억한다(편의 기능).
// - 900px 이하에서는 위쪽 막대가 되고 접기 버튼은 숨긴다(CSS).
// - '위험 알림' 옆 숫자는 '확인 필요' 알림 수다(App이 15초마다 확인).

import { useState } from 'react';
import logo from './assets/halo-logo.png';
import { Icon, type IconName } from './icons';

/** 메뉴 하나. key는 주소 # 값이다. */
export interface NavItem<K extends string> {
  key: K;
  label: string;
  icon: IconName;
}

/** 접은 상태를 기억하는 localStorage 키. */
const COLLAPSED_KEY = 'safeshift.web.sidebarCollapsed';

function readCollapsed(): boolean {
  try {
    return localStorage.getItem(COLLAPSED_KEY) === '1';
  } catch {
    return false;
  }
}

function writeCollapsed(collapsed: boolean): void {
  try {
    localStorage.setItem(COLLAPSED_KEY, collapsed ? '1' : '0');
  } catch {
    // 저장소를 못 쓰면 이번 화면에서만 유지한다.
  }
}

export function Sidebar<K extends string>({
  items,
  active,
  onSelect,
  openCount,
  name,
  managedZoneName,
  onOpenManagedZone,
  onLogout,
}: {
  items: readonly NavItem<K>[];
  active: K;
  onSelect: (key: K) => void;
  openCount: number;
  name: string;
  /** 담당 구역 이름. null이면 담당 구역 없음, undefined면 아직 불러오는 중. */
  managedZoneName: string | null | undefined;
  onOpenManagedZone: () => void;
  onLogout: () => void;
}) {
  const [collapsed, setCollapsed] = useState(readCollapsed);
  const toggle = () => {
    setCollapsed((value) => {
      writeCollapsed(!value);
      return !value;
    });
  };
  const zoneText = managedZoneName === undefined ? '' : `담당: ${managedZoneName ?? '없음'}`;

  return (
    <aside className={`side${collapsed ? ' collapsed' : ''}`} id="sidebar">
      <div className="side-brand">
        <img className="side-mark" src={logo} alt="" width={40} height={40} />
        <b className="side-name">HALO</b>
        <button
          type="button"
          className="side-toggle"
          onClick={toggle}
          aria-controls="sidebar"
          aria-expanded={!collapsed}
          aria-label={collapsed ? '메뉴 펼치기' : '메뉴 접기'}
          title={collapsed ? '메뉴 펼치기' : '메뉴 접기'}
        >
          <Icon name="chevronLeft" />
        </button>
      </div>

      {/* 창 높이가 낮으면 이 안만 스크롤한다. .side 전체에 스크롤을 주면 가장자리 접기 탭이 잘린다(PR #161 리뷰). */}
      <div className="side-scroll">
        <nav className="side-nav" aria-label="주 메뉴">
          {items.map((item) => {
            const count = item.key === 'alerts' ? openCount : 0;
            return (
              <button
                key={item.key}
                type="button"
                aria-current={item.key === active ? 'page' : undefined}
                aria-label={count > 0 ? `${item.label}, 확인 필요 ${count}건` : item.label}
                title={item.label}
                onClick={() => onSelect(item.key)}
              >
                <Icon name={item.icon} />
                <span className="side-label">{item.label}</span>
                {count > 0 && (
                  <b className="side-count" aria-hidden="true">
                    {count}
                  </b>
                )}
              </button>
            );
          })}
        </nav>

        <div className="side-foot">
          <button
            type="button"
            className="side-user"
            onClick={onOpenManagedZone}
            title="담당 구역 바꾸기"
            aria-label={`${name}, ${zoneText || '담당 구역'}. 담당 구역 바꾸기`}
          >
            <span className="side-avatar" aria-hidden="true">
              {name.slice(0, 1)}
            </span>
            <span className="side-user-text">
              <b>{name}</b>
              <small>{zoneText}</small>
            </span>
          </button>
          <button type="button" className="side-logout" onClick={onLogout} aria-label="로그아웃" title="로그아웃">
            <Icon name="logout" />
            <span className="side-label">로그아웃</span>
          </button>
        </div>
      </div>
    </aside>
  );
}
