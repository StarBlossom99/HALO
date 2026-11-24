// 관리자 웹 대시보드 빌드 설정.
// - 빌드 결과는 server/src/main/resources/static/으로 내보내 Spring Boot가 같은 주소(8081)로 내보낸다.
//   같은 주소라 CORS가 필요 없다(git에는 올리지 않음, .gitignore).
// - 개발 서버(npm run dev)는 /api 요청을 로컬 서버로 넘긴다. 서버 주소가 다르면 SAFESHIFT_API 환경 변수로 바꾼다.
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// 개발 서버가 /api를 넘길 서버 주소. 팀 표준 포트는 8081이다(CLAUDE.md "빌드와 실행").
const apiTarget = process.env.SAFESHIFT_API ?? 'http://localhost:8081';

export default defineConfig({
  plugins: [react()],
  build: {
    // 서버 정적 파일 폴더로 바로 내보낸다. 서버 보안 설정이 열어 둔 경로(/, /index.html, /assets/**)와 맞춘다.
    outDir: '../server/src/main/resources/static',
    emptyOutDir: true,
    assetsDir: 'assets',
  },
  server: {
    port: 5173,
    proxy: {
      '/api': { target: apiTarget, changeOrigin: true },
    },
  },
});
