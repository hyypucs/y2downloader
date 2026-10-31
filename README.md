# Y2 Downloader (Android)

웹페이지 주소를 넣으면 그 페이지 안의 동영상을 찾아 mp4로 저장하는 개인용 안드로이드 앱.
서버 버전(xdownload의 웹페이지 다운로드 기능)과 같은 추출 파이프라인을 앱으로 옮긴 것이다.

## 기능

- 페이지 URL 입력 → 동영상 스트림 자동 추출 → mp4 저장 (다운로드/Y2Downloader 폴더)
- 브라우저에서 **공유 → Y2 Downloader**로 URL 받기, 클립보드 링크 제안
- 화질 선택: 최고화질 / 1080p / 720p / 480p (재생목록에 있는 화질 중 선택한 상한 이하 최고)
- 파일명은 페이지에 표시되는 동영상 제목으로 자동 지정
- 다운로드 진행률·속도 표시, 완료 알림, 중단된 작업은 받은 구간부터 이어받기
- 완료 파일 바로 열기 / 다른 앱으로 공유

## 추출 방식 (3단계)

1. **정적 스캔** — HTML에서 직접 m3u8/mpd 링크와 iframe 주소를 찾는다.
2. **WebView 캡처** — 실제 WebView로 페이지를 열고 네트워크 요청에서 `.m3u8`/`.mpd`를 가로챈다.
   페이지 자체의 JavaScript가 세션 발급 같은 사전 절차를 수행하므로 사이트별 전용 코드가 필요 없고,
   iframe 안의 동영상도 출처와 상관없이 네트워크 단계에서 잡힌다.
3. **상호작용** — 재생 버튼을 눌러야 스트림이 나오는 구조(광고 후 재생 등)를 위해
   플레이 버튼을 자동으로 클릭한다. 추출 화면에 실제 페이지가 보이므로,
   자동 클릭이 안 통하면 사용자가 직접 눌러도 된다.

사이트에 따라 세션 핸드셰이크(페이지 마크업의 data-session1 → 세션 발급 →
서명된 플레이어 페이지의 TVP_CONFIG)를 직접 실행하는 체인도 1단계에서 시도한다.
일부 플레이어/CDN은 TLS 지문으로 크롬만 통과시키는 게이트가 있어, 그런 호스트의
요청은 Play services가 제공하는 크롬 네트워크 스택(Cronet)으로 우회한다 —
세션 체인의 플레이어 페이지 조회와, 전송 단계에서 실패한 재생목록·세그먼트
조회가 대상이다. Cronet을 쓸 수 없는 기기에서는 기존 방식으로 동작한다.

## 다운로드 엔진

- Media3 Transformer를 쓰지 않고 자체 HLS 엔진을 구현했다 (재인코딩 없음, 세그먼트 단위 이어받기):
  마스터 재생목록 파싱 → 화질 선택 → 세그먼트 병렬 다운로드(AES-128 복호화 포함) →
  TS 결합 → `MediaExtractor`/`MediaMuxer`로 mp4 무손실 변환
- 분리형 오디오 렌디션(HLS alternate audio)이 있으면 함께 받아서 합친다
- 다운로드는 포그라운드 서비스에서 실행되어 화면을 꺼도 계속된다
- DASH(.mpd)는 아직 지원하지 않는다 (찾으면 안내 후 종료)

## 보안 메모

- WebView: 파일/콘텐츠 접근 차단, JavaScript 브릿지 없음, 다중 창 차단
- 입력 URL: http/https만 허용, 사설 IP(공유기·NAS 등 내부 주소) 차단
- 비 http(s) 스킴(intent:, file: 등) 네비게이션 차단

## 빌드

이 저장소에는 소스만 들어 있다. Gradle 배포본과 모든 라이브러리 의존성은
빌드할 때 다운로드한다.

```bash
./build.sh debug              # 디버그 빌드
./build.sh release            # 릴리스 빌드 (아래 서명 설정 시 서명됨)
./build.sh release --install  # 릴리스 빌드 후 연결된 기기에 설치
./build.sh debug --install    # 디버그 빌드 후 설치
```

`build.sh`는 빌드 도구를 프로젝트 안이 아니라 **맥 공용 위치**에서 찾는다.
JDK는 Android Studio 번들 JBR(없으면 macOS `java_home`), Gradle은
`./gradlew` → `$GRADLE_HOME` → 공용 위치에 이미 있는 호환 버전
(8.9 이상 8.x) 중 가장 최신 → PATH의 `gradle` 순으로 찾고,
어디에도 없으면 공용 위치 `~/.local/gradle/`에 **8.10.2**를 한 번만
내려받아 모든 프로젝트가 함께 쓴다.
Android Studio에서 그냥 열어도 된다.

### 릴리스 서명

서명 정보는 저장소에 넣지 않고 **환경변수**로만 읽는다. 아래 중 한 계열이 설정되어 있으면
릴리스 빌드가 그 키로 서명되고, 없으면 unsigned로 빌드된다.

- `Y2_KEYSTORE_PATH`, `Y2_STORE_PASS`, `Y2_KEY_PASS`, `Y2_KEY_ALIAS`
- 또는 `S_*`, 또는 접두사 없는 `KEYSTORE_PATH` / `STORE_PASS` / `KEY_PASS` / `KEY_ALIAS`

### 요구 사양

- Android Studio 최신, JDK 17, Android SDK 35
- 앱 실행: Android 10 (API 29) 이상
