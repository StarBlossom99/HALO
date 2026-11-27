// 현장 현황 지도에서 떠오른 동(A~D)을 그리는 그림.
// - 시안 `HALO-dashboard-compact.html`(2026-11-27)의 동별 그림을 그대로 옮겼다. 공장 배치도(factory-map.webp)를 흑백으로 깔고,
//   그 동의 건물·이름판만 동별 컬러 참고 그림(assets/map-*.webp)으로 덮는다. 좌표는 모두 시안 값 그대로다.
// - 각 그림의 viewBox는 factoryMap.ts의 그 동 crop(가로 × 세로)과 같아, 작업자 핀이 같은 자리에 놓인다.
// - SVG id는 문서 전체에서 하나여야 한다. 떠오른 동은 한 번에 하나만 그리므로 겹치지 않는다.

import factoryMap from './assets/factory-map.webp';
import aMapRaised from './assets/map-a-raised.webp';
import aMapReference from './assets/map-a-reference.webp';
import bMapReference from './assets/map-b-reference.webp';
import cMapReference from './assets/map-c-reference.webp';
import dMapRaised from './assets/map-d-raised.webp';
import dMapFullReference from './assets/map-d-reference.webp';
import dMapShelfReference from './assets/map-d-shelf-reference.webp';
import { MAP_HEIGHT, MAP_WIDTH, type BuildingKey } from './factoryMap';

/** 떠오른 동 그림. 핀은 DashboardTab이 그 위에 올린다. */
export function ZoneArtwork({ buildingKey }: { buildingKey: BuildingKey }) {
  switch (buildingKey) {
    case 'A':
      return <PaintedAMap />;
    case 'B':
      return <PaintedBMap />;
    case 'C':
      return <PaintedCMap />;
    case 'D':
      return <PaintedDMap />;
  }
}

/**
 * 전체 배치도 그림에 거는 색 필터(styles.css `.ov-factory-overview img`가 `url(#halo-factory-color)`로 씀).
 * 칠해진 곳(채도가 있는 곳)만 차가운 회색 계열로 바꾸고, 종이 배경은 그대로 둔다. 전체 배치도에 한 번 그린다.
 */
export function FactoryColorFilter() {
  return (
    <svg width="0" height="0" aria-hidden="true" style={{ position: 'absolute', pointerEvents: 'none' }}>
      <defs>
        <filter id="halo-factory-color" x="0%" y="0%" width="100%" height="100%" colorInterpolationFilters="sRGB">
          <feColorMatrix in="SourceGraphic" values="1 0 0 0 0  1 0 0 0 0  1 0 0 0 0  0 0 0 1 0" result="redChannel" />
          <feColorMatrix in="SourceGraphic" values="0 1 0 0 0  0 1 0 0 0  0 1 0 0 0  0 0 0 1 0" result="greenChannel" />
          <feColorMatrix in="SourceGraphic" values="0 0 1 0 0  0 0 1 0 0  0 0 1 0 0  0 0 0 1 0" result="blueChannel" />
          <feBlend in="redChannel" in2="greenChannel" mode="lighten" result="upperPair" />
          <feBlend in="upperPair" in2="blueChannel" mode="lighten" result="upperChannel" />
          <feBlend in="redChannel" in2="greenChannel" mode="darken" result="lowerPair" />
          <feBlend in="lowerPair" in2="blueChannel" mode="darken" result="lowerChannel" />
          <feBlend in="upperChannel" in2="lowerChannel" mode="difference" result="colorRange" />
          {/* 종이 배경은 남기고, 칠한 곳 가장자리는 부드럽게 */}
          <feColorMatrix in="colorRange" values="0 0 0 0 0  0 0 0 0 0  0 0 0 0 0  85 0 0 0 -1.666667" result="paintMask" />
          <feColorMatrix in="SourceGraphic" type="saturate" values="0" result="surfaceLightness" />
          {/* 차가운 콘크리트 그림자, 무채색 중간, 옅은 돌색 밝은 곳 */}
          <feComponentTransfer in="surfaceLightness" result="neutralPaint">
            <feFuncR type="table" tableValues=".071 .208 .467 .722 .922" />
            <feFuncG type="table" tableValues=".090 .239 .478 .722 .922" />
            <feFuncB type="table" tableValues=".110 .271 .478 .690 .890" />
          </feComponentTransfer>
          <feComposite in="neutralPaint" in2="paintMask" operator="in" result="paintOnly" />
          <feComposite in="paintOnly" in2="SourceGraphic" operator="over" />
        </filter>
      </defs>
    </svg>
  );
}

// ── A동 ──

/** A동 재질 윤곽(A crop 590 × 422 기준). [색, 불투명도, 다각형들] */
const A_MAP_PAINT: [string, number, string[]][] = [
  // 콘크리트 바닥과 오른쪽 통로
  ['#999da0', 0.4, ['69,295 284,152 408,224 195,363', '285,115 399,72 471,106 384,167', '366,328 561,151 590,148 590,181 366,339']],
  // 베이지 벽과 그늘진 상차 칸
  [
    '#efd4ac',
    0.78,
    [
      '406,18 534,88 531,136 499,117 499,91 471,107 405,73',
      '20,273 194,366 194,416 174,403 174,370 136,346 136,387 89,360 89,316 69,305 20,330',
      '287,118 411,198 392,218 286,154',
      '252,343 299,369 299,401 252,372',
      '348,338 413,373 388,392 345,369',
    ],
  ],
  [
    '#d4b699',
    0.58,
    [
      '20,268 398,12 398,73 283,153 72,292',
      '200,368 247,335 247,378 200,413',
      '302,368 344,336 344,375 302,401',
      '293,303 560,122 562,149 376,295 351,311 315,291',
    ],
  ],
  // 주황 칸막이와 안쪽 벽면
  [
    '#edac70',
    0.72,
    [
      '386,168 499,90 500,115 471,106 460,114 450,122 450,135 395,174',
      '463,116 492,133 492,156 463,138',
      '363,339 431,292 431,326 421,333 421,307 399,321 399,350 389,356',
      '434,293 513,235 513,258 495,248 465,277 465,284 450,300',
      '517,235 544,248 544,271 517,256',
      '541,219 583,190 583,208 557,227 550,228',
      '370,410 414,376 416,396 385,421 371,421',
    ],
  ],
  // 팔레트와 상자는 원래 선을 살린다
  [
    '#ebc164',
    0.78,
    [
      '316,124 326,116 342,121 342,138 329,138 316,132',
      '340,125 355,125 368,137 371,155 363,159 341,145',
      '417,164 426,156 435,163 436,177 426,181 417,175',
      '436,166 447,155 459,161 459,181 452,187 437,178',
      '271,218 286,207 297,212 303,221 300,231 290,237 271,227',
      '157,342 177,331 189,339 188,347 170,356 157,348',
    ],
  ],
];

/** 참고 그림에 찍힌 표시 4개의 중심. 가려서 앱의 핀만 보이게 한다. */
const A_REFERENCE_MARKER_CENTERS: [number, number][] = [
  [425, 489],
  [496, 458],
  [575, 487],
  [631, 402],
];

/** 확대한 영역 안은 컬러 참고 그림을 쓴다. 찍힌 표시 4개는 가린다. */
function AMapReferenceLayer() {
  return (
    <svg width={590} height={422} viewBox="292 101 814 587" preserveAspectRatio="none" overflow="hidden">
      <defs>
        <radialGradient id="halo-a-reference-marker-fade">
          <stop offset="73%" stopColor="#000" />
          <stop offset="100%" stopColor="#fff" />
        </radialGradient>
        <image id="halo-a-reference-art" href={aMapReference} width={1376} height={768} />
        {/* C와 맞닿는 가장자리와 D에 붙은 아래 가장자리 */}
        <clipPath id="halo-a-c-overlap">
          <polygon transform="translate(292 101)" points="500,472 814,248 814,490 678,587 503,587 503,565 572,520" />
        </clipPath>
        <mask
          id="halo-a-reference-mask"
          maskUnits="userSpaceOnUse"
          x={292}
          y={101}
          width={814}
          height={587}
          style={{ maskType: 'luminance' }}
        >
          <rect x={292} y={101} width={814} height={587} fill="#fff" />
          {A_REFERENCE_MARKER_CENTERS.map(([cx, cy]) => (
            <circle key={cx} cx={cx} cy={cy} r={43} fill="url(#halo-a-reference-marker-fade)" />
          ))}
        </mask>
      </defs>
      <g mask="url(#halo-a-reference-mask)">
        <use href="#halo-a-reference-art" />
        <g clipPath="url(#halo-a-c-overlap)">
          <use href="#halo-a-reference-art" className="ov-a-map-base" />
        </g>
      </g>
    </svg>
  );
}

function PaintedAMap() {
  return (
    <svg className="ov-lift-color ov-a-map-art" viewBox="0 0 590 422" aria-hidden="true">
      <defs>
        <clipPath id="halo-a-sign-outline">
          <polygon points="136,58 230,0 255,0 255,47 145,117 137,116" />
        </clipPath>
        <filter id="halo-a-sign-color" colorInterpolationFilters="sRGB">
          <feColorMatrix type="saturate" values="0" />
          <feComponentTransfer>
            <feFuncR type="table" tableValues="0 .10 .18 .25 .31 .38 .49 .78 .96" />
            <feFuncG type="table" tableValues="0 .10 .18 .25 .30 .37 .47 .70 .88" />
            <feFuncB type="table" tableValues="0 .10 .17 .24 .29 .35 .42 .47 .65" />
          </feComponentTransfer>
        </filter>
      </defs>
      <image href={factoryMap} x={-100} y={-88} width={MAP_WIDTH} height={MAP_HEIGHT} className="ov-a-map-base" />
      <image href={aMapRaised} width={590} height={422} />
      {A_MAP_PAINT.map(([fill, opacity, outlines]) => (
        <g key={fill} className="ov-a-map-paint" fill={fill} opacity={opacity}>
          {outlines.map((points) => (
            <polygon key={points} points={points} />
          ))}
        </g>
      ))}
      <g clipPath="url(#halo-a-sign-outline)">
        <image href={factoryMap} x={-100} y={-88} width={MAP_WIDTH} height={MAP_HEIGHT} filter="url(#halo-a-sign-color)" />
      </g>
      <AMapReferenceLayer />
    </svg>
  );
}

// ── B동 ──

function PaintedBMap() {
  return (
    <svg className="ov-lift-color ov-warehouse-map-art" viewBox="0 0 685 362" aria-hidden="true">
      <defs>
        <svg id="halo-b-reference-art" width={685} height={362} viewBox="260 159 880 450" preserveAspectRatio="none" overflow="hidden">
          <image href={bMapReference} width={1376} height={768} />
        </svg>
        {/* 참고 그림의 B동 벽과 이름판(계단참 포함) */}
        <clipPath id="halo-b-reference-zone">
          <polygon points="0.00,115.84 160.35,0.00 508.30,197.09 536.32,176.17 636.74,230.88 636.74,256.62 674.10,284.77 674.10,329.82 644.52,351.54 577.58,314.54 553.45,333.84 494.29,302.47 494.29,261.44 403.22,337.87 334.72,298.45 274.00,262.25 207.84,228.46 148.68,193.07 98.86,231.68 56.05,203.52 0.00,234.09" />
          <polygon points="335.49,0.00 356.51,0.00 467.82,49.07 471.72,51.48 468.60,115.84 463.93,116.64 335.49,41.83" />
        </clipPath>
      </defs>
      <use href="#halo-b-reference-art" className="ov-warehouse-map-base" />
      <use href="#halo-b-reference-art" clipPath="url(#halo-b-reference-zone)" />
    </svg>
  );
}

// ── C동 ──

/** 윤곽은 참고 그림의 C동 바깥 벽과 높인 통로를 따른다. */
function PaintedCMap() {
  return (
    <svg className="ov-lift-color ov-warehouse-map-art" viewBox="0 0 610 308" aria-hidden="true">
      <defs>
        <svg id="halo-c-reference-art" width={610} height={308} viewBox="178 207 850 426" preserveAspectRatio="none" overflow="hidden">
          <image href={cMapReference} width={1200} height={896} />
        </svg>
        <clipPath id="halo-c-reference-zone">
          <polygon points="27.99,182.92 254.05,20.24 288.49,40.49 350.21,9.40 606.41,149.66 530.34,216.18 442.07,168.46 411.93,135.92 391.12,109.90 376.76,104.84 213.14,234.25 166.49,268.23 112.67,239.31 108.36,271.85 78.94,300.05 33.01,281.97 33.01,246.54 83.96,212.56" />
        </clipPath>
      </defs>
      <use href="#halo-c-reference-art" className="ov-warehouse-map-base" />
      <use href="#halo-c-reference-art" clipPath="url(#halo-c-reference-zone)" />
    </svg>
  );
}

// ── D동 ──

/** 이름판과 드러난 벽면에 색을 되살린다. 상자 색은 따로 두어 원래 가장자리와 나뭇결이 보이게 한다. */
const D_WALL_BOXES = [
  '357,268 367,258 379,264 379,271 367,280 357,276',
  '373,259 376,247 382,242 391,247 390,252 382,261',
  '379,245 391,235 401,241 401,247 388,255 379,251',
  '424,214 434,204 445,208 445,214 428,227 424,223',
  '463,185 476,172 486,177 486,180 472,191 463,190',
  '481,174 493,169 500,173 492,178 486,179',
  '536,76 546,70 554,73 559,83 555,92 541,87',
  '556,87 568,79 576,84 576,93 569,98 559,94',
  '574,96 585,90 591,96 598,100 595,108 587,110 577,104',
];

/** 바깥 벽은 앞의 D 그림을 쓰고, 두 그림에 같이 보이는 가운데 선반·바닥은 새 참고 그림을 쓴다. */
function PaintedDMap() {
  return (
    <svg className="ov-lift-color ov-warehouse-map-art" viewBox="0 0 626 365" aria-hidden="true">
      <defs>
        <svg id="halo-d-reference-art" width={626} height={365} viewBox="259 135 881 531" preserveAspectRatio="none" overflow="hidden">
          <image href={dMapFullReference} width={1376} height={768} />
        </svg>
        <clipPath id="halo-d-wall-and-sign">
          <polygon points="465,259 469,252 476,252 616,329 620,337 620,365 603,365 468,302 465,296" />
          <polygon points="338,301 462,193 485,177 523,158 554,150 596,114 610,80 614,81 612,124 596,151 555,189 515,205 469,229 338,345" />
          <polygon points="510,58 535,46 612,81 598,113 581,104 548,90 520,89 512,81" />
        </clipPath>
        <mask id="halo-d-reference-zone" maskUnits="userSpaceOnUse" x={0} y={0} width={626} height={365} style={{ maskType: 'alpha' }}>
          <image href={dMapRaised} width={626} height={365} />
        </mask>
        <filter id="halo-d-reference-blend">
          <feGaussianBlur stdDeviation={6} />
        </filter>
        <mask id="halo-d-shelf-zone" maskUnits="userSpaceOnUse" x={0} y={0} width={626} height={365} style={{ maskType: 'alpha' }}>
          <polygon
            points="96,145 231,41 270,33 312,59 360,102 365,133 350,159 300,205 253,236 230,223 211,207 168,189 123,171"
            fill="#fff"
            filter="url(#halo-d-reference-blend)"
          />
        </mask>
      </defs>
      <use href="#halo-d-reference-art" className="ov-warehouse-map-base" />
      <g mask="url(#halo-d-reference-zone)">
        <use href="#halo-d-reference-art" />
        <g mask="url(#halo-d-shelf-zone)">
          <image
            href={dMapShelfReference}
            width={1376}
            height={768}
            transform="matrix(0.684458413 0.003129464 -0.000894132 0.653163776 -290.715596576 -182.256700964)"
          />
        </g>
      </g>
      <use href="#halo-d-reference-art" clipPath="url(#halo-d-wall-and-sign)" />
      <g fill="#f1bb71" opacity={0.6} className="ov-d-box-paint">
        {D_WALL_BOXES.map((points) => (
          <polygon key={points} points={points} />
        ))}
      </g>
    </svg>
  );
}
