// 사이드바·위쪽 줄에 쓰는 줄 아이콘(24px 격자). 경로는 HALO 시안(2026-11-25)과 같다.

const PATHS = {
  grid: 'M3 3h7v7H3z M14 3h7v7h-7z M3 14h7v7H3z M14 14h7v7h-7z',
  bell: 'M5 16h14l-2-3V9a5 5 0 0 0-10 0v4z M10 20h4',
  people:
    'M15 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2 M19 14a4 4 0 0 1 3 4v3 M8.5 11a4 4 0 1 0 0-8 4 4 0 0 0 0 8z M16 4a3.5 3.5 0 0 1 0 7',
  clock: 'M12 7v5l3 2 M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0z',
  doc: 'M5 3h10l4 4v14H5z M8 11h8 M8 15h8',
  chevronLeft: 'M14.5 6l-6 6 6 6',
  logout: 'M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4 M16 17l5-5-5-5 M21 12H9',
  soundOff: 'M11 5 6 9H2v6h4l5 4z M23 9l-6 6 M17 9l6 6',
  pin: 'M12 21s-7-6.2-7-11.5a7 7 0 0 1 14 0C19 14.8 12 21 12 21z M12 12a2.5 2.5 0 1 0 0-5 2.5 2.5 0 0 0 0 5z',
  warning: 'M12 3 2 20h20z M12 9v4 M12 16h.01',
  pulse: 'M2 12h5l3-7 4 14 3-7h5 M4 5a10 10 0 0 1 16 0 M4 19a10 10 0 0 0 16 0',
  watch: 'M9 5l1-3h4l1 3 M9 19l1 3h4l1-3 M8 5h8a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2z M12 8v4l2 1',
  check: 'm4 12 5 5L20 6',
  refresh: 'M20 5v5h-5 M4 19v-5h5 M20 10A8 8 0 0 0 6 6 M4 14a8 8 0 0 0 14 4',
  lock: 'M5 10h14v11H5z M8 10V7a4 4 0 0 1 8 0v3',
  chevronRight: 'M9.5 6l6 6-6 6',
  phoneOff: 'M8 3h8a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z M11 18h2 M3 3l18 18',
  battery: 'M3 8h15v8H3z M21 11v2 M6 11v2',
  calendar: 'M4 6h16v15H4z M4 10h16 M8 3v5 M16 3v5',
  search: 'M11 18a7 7 0 1 0 0-14 7 7 0 0 0 0 14z M20 20l-4-4',
} as const;

export type IconName = keyof typeof PATHS;

/** 장식 아이콘. 뜻은 옆 글자나 버튼의 aria-label이 전한다. */
export function Icon({ name, className = 'ico' }: { name: IconName; className?: string }) {
  return (
    <svg
      className={className}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.65"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <path d={PATHS[name]} />
    </svg>
  );
}
