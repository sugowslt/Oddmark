# 무료 Colab 실행 환경

[`oddmark_colab_runtime.ipynb`](../notebooks/oddmark_colab_runtime.ipynb)는 TabM·CatBoost 재학습을 위한 실행 환경을 준비한다. 고정 난수로 생성한 입력으로 GPU 속도·메모리와 저장·복원을 확인한다. 금융 데이터 학습이나 이상거래 탐지 성능을 측정하는 노트북은 아니다.

## 실행 순서

1. Colab에서 노트북을 업로드하고 Python 3, T4 GPU, 표준 메모리로 연결한다. 리소스 화면에서 무료 계정 상태를 확인한다.
2. 위에서부터 실행한다. 무료 GPU가 할당되지 않으면 중단한다. 유료 플랜·컴퓨팅 단위·Google Cloud·외부 API로 전환하지 않는다.
3. 준비한 입력 ZIP을 직접 업로드하고 결과·체크포인트를 내려받는다. Drive 연결은 비활성화한다. 현재 작업에서는 추가 Google 계정 권한을 요청하지 않는다.
4. 결과 묶음을 내려받고 실측 보고서를 보관한다. 본 학습에 앞서 실제 입력 차원·임베딩·모델 크기·데이터 읽기 방식으로 다시 확인한다.
5. 작업이 끝나면 런타임을 해제한다. 세션을 유지하기 위한 자동 클릭·재접속이나 여러 계정 사용은 하지 않는다.

## 설정과 근거

| 항목 | 설정 | 근거·적용 범위 |
| --- | --- | --- |
| 패키지 | TabM 0.0.3, CatBoost 1.2.10, rtdl-num-embeddings 0.0.12 | 직접 의존성을 고정한다. Colab 기본 PyTorch·CUDA와 나머지 라이브러리는 보고서에 기록한다. 완전한 의존성 잠금은 아니다. |
| 연산 정밀도 | FP32와 FP16 비교, 실제 BF16 지원 시 후보 추가 | FP16은 autocast·GradScaler를 함께 사용한다. 초기 점수 차이와 유한한 손실을 확인한다. 실제 검증 자료에서 성능을 다시 비교해야 한다. |
| 배치 크기 | 512·1024·2048 실측 | 4단계 워밍업 후 8단계를 3회 측정한다. GPU 동기화와 CPU→GPU 복사를 포함한다. 처리량 차이가 5% 이내이면 작은 배치를 선택한다. |
| GPU 메모리 | 시험 후보는 총 VRAM의 60% 미만 예약 메모리 | 데이터·임베딩·평가용 공간을 남긴다. 실제 모델에서는 다시 확인한다. |
| CPU·입력 전송 | CPU 스레드 최대 2개, 벡터화 배열의 worker 0, pinned memory·비동기 전송 | 할당 CPU를 넘는 작업자 수를 강제하지 않는다. 원본 JSON 파싱은 학습 루프에서 분리한다. |
| 저장 위치 | 학습 입력과 임시 체크포인트는 `/content`, 보존할 결과는 직접 다운로드 | 세션 종료 시 `/content` 파일을 잃을 수 있다. C2의 배열 묶음은 업로드 후 해시를 검증하고 메모리 매핑으로 읽는다. |
| 학습 상태 | 가중치·optimizer·scaler·scheduler·난수·샘플 생성기·진행 위치·입력 계약 | 같은 다음 학습 단계의 샘플과 가중치를 비교한다. 시험의 성공을 전체 데이터 학습 재개 성공으로 일반화하지 않는다. |
| 저장 확인 | 임시 파일 저장, SHA-256 검증, 완료 목록을 마지막에 기록 | 로컬 임시 저장만으로 보존됐다고 판단하지 않는다. 다운로드한 체크포인트를 다시 올려 다음 학습 단계가 일치하는지 확인한다. |
| CatBoost | GPU 0, `gpu_ram_part=0.6` | GPU 학습과 모델 저장·재읽기를 확인한다. GPU 재학습 결과의 완전한 결정성은 보장하지 않는다. |
| `torch.compile` | 기본 비활성 | 최종 모델 구조가 정해진 C3에서 컴파일 시간까지 포함해 비교한다. 짧은 실행에서 컴파일 비용이 이득을 상쇄할 수 있다. |

`runtime-profile.json`은 본 학습에 전달할 실행 설정 후보다. 정확도를 최적화한 하이퍼파라미터가 아니다. TabM의 내부 예측별 손실을 먼저 계산해 평균하며, 예측을 평균한 뒤 학습 손실을 계산하지 않는다.

## 2026-10-14 실측

무료 계정의 Tesla T4에서 실행했다. GPU 메모리는 14.56 GiB, 시스템 RAM 표시는 12.7 GB, CPU는 2개였다. PyTorch 2.11.0+cu130, NumPy 2.1.3, scikit-learn 1.6.1을 사용했다. 할당 조건은 다음 세션에서 달라질 수 있다.

TabM 시험 구조는 수치 입력 128개, 범주 입력 2개, 내부 모델 32개, 블록 3개, 블록 너비 256이다. 실제 금융 모델의 입력 계약이나 구조를 확정한 값은 아니다.

| 정밀도 | 배치 | 처리량, 행/초 | 최대 예약 GPU 메모리 |
| --- | ---: | ---: | ---: |
| FP32 | 512 | 43,794.7 | 254 MiB |
| FP32 | 1,024 | 50,658.7 | 482 MiB |
| FP32 | 2,048 | 53,147.9 | 918 MiB |
| FP16 | 512 | 56,703.8 | 210 MiB |
| FP16 | 1,024 | 61,735.6 | 388 MiB |
| **FP16** | **2,048** | **65,890.7** | **790 MiB** |

각 처리량은 3회 측정의 중앙값이다. 같은 배치 2,048에서 FP16의 처리량은 23.98% 높았고 예약 메모리는 13.94% 적었다. 난수 입력의 짧은 시험으로 얻은 결과다. 전체 학습 시간이나 금융 판별 성능의 개선율로 해석하지 않는다.

후보 6개 모두 유한한 손실과 메모리 기준을 통과했다. 선택 후보의 초기 FP32 대비 점수 차이는 최대 약 0.00000554였다. TabM 재개 시험의 가중치 차이와 CatBoost GPU 모델 저장·재읽기 점수 차이는 각각 0이었다. 런타임 검사 8개는 성공했고 실패·오류·건너뜀은 0개였다. TabM 시험의 가중치 차이를 Python 숫자로 변환할 때 autograd 경고 1건이 발생했으며 검사는 통과했다. 본 학습은 실행하지 않았다.

## 본 학습에서 연결할 항목

2026-10-15에는 보관한 시험 결과를 새 세션으로 복구했다. 당시 Drive에 저장하고 다시 읽은 체크포인트 61,143바이트의 SHA-256이 원본과 일치했고, 결과도 로컬로 내려받았다. 이후 불필요한 권한을 제거하기 위해 Google Drive for desktop의 전체 권한을 철회했다. Drive 파일 권한만 선택한 재연결에서는 추가 권한이 함께 표시됐고 `credential propagation was unsuccessful` 오류가 발생했다. 다시 전체 권한을 철회했으며 현재 Drive는 연결하지 않는다. 과거의 저장 검증을 현재 연결 상태로 해석하지 않는다.

C2에서는 실제 데이터의 크기와 시간 계약을 확정한다. 전처리 결과는 학습·개발·교정·평가로 분리하고 필요한 배열만 읽는다. Colab의 표준 RAM을 넘는 전체 원본 적재를 피한다. 런타임 저장 공간이 부족하면 유료 확장 없이 중단한다. 입력 준비와 제한은 [Colab 학습 입력](colab-data.md)에 기록한다.

C3에서는 검증된 저장 함수를 5분 간격, epoch 종료, 정상 중단 지점에 연결한다. 각 실행은 종료 전에 결과를 내려받을 수 있는 길이로 제한한다. 다운로드 전 세션이 강제 종료되면 저장했던 `/content` 파일도 잃을 수 있다. 모델·전처리·입력 순서·데이터 해시가 일치할 때만 재개한다. 여러 배치의 gradient accumulation이나 별도 데이터 로더를 추가하면 그 상태도 저장·검증해야 한다.

CatBoost 본 학습은 `allow_writing_files=True`, `save_snapshot=True`, `snapshot_interval=300`과 실행별 snapshot 경로를 사용한다. 모델 `.cbm` 저장·재읽기는 학습 중단 snapshot 복원과 다른 검증이다. 진행 중 쓰이는 snapshot을 동시에 복사하지 않으며, 유효한 영구 snapshot 복원은 C4에서 확인한다.

무료 Colab의 GPU 종류·연속 실행·최대 수명은 보장되지 않는다. 공식 FAQ의 최대 12시간도 보장 시간이 아니다. 유료 전환이나 무료 제한 회피로 실행을 유지하지 않는다.

## 참고 자료

- [Colab 공식 FAQ: 무료 자원, Drive I/O, 종료](https://research.google.com/colaboratory/faq.html)
- [TabM 연구진의 AMP·compile 사용 지침](https://github.com/yandex-research/tabm/blob/main/paper/bin/model.py)
- [PyTorch AMP, GradScaler, 저장·복원](https://docs.pytorch.org/tutorials/recipes/recipes/amp_recipe.html)
- [PyTorch 성능 설정과 데이터 전송](https://docs.pytorch.org/tutorials/recipes/recipes/tuning_guide.html)
- [T4 혼합 정밀도 사용자 경험과 문제 보고](https://discuss.pytorch.org/t/models-cant-seem-to-learn-with-fp16-training-and-time-taken-for-training-is-absurd/128511)
- [다른 GPU와 T4의 AMP 비교 사례](https://discuss.pytorch.org/t/amp-automatic-mixed-precision-training-slower-than-the-normal-model/102614/4)
- [CatBoost 학습 중단 후 복원](https://catboost.ai/docs/en/features/snapshots)

공개 사용자 사례는 설정 후보와 실패 조건을 찾는 데 사용했다. 환경과 모델이 다른 사례의 속도 수치를 이 프로젝트의 개선율로 사용하지 않는다.
