# 공개 범위와 검증 조건

이 저장소는 실행 코드, 모델 실험 코드와 요약 보고서를 포함합니다. 현재 소스는 2026년 12월 2일 확인한 대시보드와 거래 검토 규칙을 포함합니다. [개발 진행 기록](development-history.md)은 실제 작업 기록을 바탕으로 날짜별로 사후 정리했습니다. 과거 각 날짜의 전체 소스 상태를 복원한 것은 아닙니다.

## 데이터와 로컬 실행

AI Hub 원본 거래, 원본에서 추출한 재생용 거래, 입력 특징 배열, 개인 실행 상태와 비공개 체크포인트는 공개하지 않습니다. 데이터 이용 및 클라우드 전송 승인은 공개 재배포 허가와 구분합니다. 데이터 준비는 [Colab 학습 입력](colab-data.md)을 참고하십시오.

서버는 로컬 데모와 연구용입니다. 기본 수신 주소는 127.0.0.1이며 인증과 TLS를 제공하는 운영 서비스로 검증하지 않았습니다. 외부에 그대로 노출하지 마십시오. 경보 점수는 실제 금융 사기를 확정하는 판정이 아닙니다.

선택 기능인 이체 거래 재생은 별도로 준비한 `server/src/main/resources/static/bank-replay.json`이 필요합니다. 이 파일은 원본에서 추출한 거래를 포함하므로 배포본에서 제외했습니다. 파일이 없으면 재생 버튼이 활성화되지 않고 준비 실패가 표시됩니다.

## 테스트와 재현 범위

공개하지 않는 원본 거래 표본·특징 응답·상세 진단 보고서를 직접 읽는 아래 검증 파일은 로컬에 보존하고 공개본에서 제외했습니다. 이는 해당 검증이 통과했거나 동일하게 재현된다는 주장이 아닙니다. 학습과 전체 모델 검증에는 별도 승인된 데이터 및 모델 파일이 필요합니다.

- `server/src/test/kotlin/com/sugowslt/oddmark/fiveclass/CardFiveClassArrivalTest.kt`
- `server/src/test/kotlin/com/sugowslt/oddmark/fiveclass/CardFiveClassCandidateTest.kt`
- `server/src/test/kotlin/com/sugowslt/oddmark/fiveclass/CardFiveClassClientTest.kt`
- `server/src/test/kotlin/com/sugowslt/oddmark/fiveclass/CardFiveClassObservedCaptureTest.kt`
- `server/src/test/resources/card-fiveclass/golden-vector.json`
- `server/src/test/resources/card-fiveclass/provenance.json`
- `server/src/test/resources/card-fiveclass/recorded-response-0.json`
- `server/src/test/resources/card-fiveclass/recorded-response-1.json`
- `server/src/test/resources/card-fiveclass/recorded-response-2.json`
- `server/src/test/resources/card-fiveclass/recorded-response-3.json`
- `server/src/test/resources/card-fiveclass/recorded-response-4.json`
- `server/src/test/resources/card-fiveclass/recorded-response-5.json`
- `tests/test_bank_peer_fusion_relative.py`
- `tests/test_bank_peer_fusion_uniform.py`
- `tests/test_xgb_window_preview.py`

공개 구성의 검증 결과는 Python 소스 문법 검사와 Kotlin 컴파일, 임시 메모리 H2 및 모의 HTTP 모델을 사용한 카드 API 테스트로 구분해 기록합니다. 모의 모델을 사용하는 계약 테스트는 실제 신경망 추론이나 모델 성능을 검증하지 않습니다. 비공개 데이터가 필요한 전체 실험 재현은 이 공개본만으로 검증하지 않았습니다.
