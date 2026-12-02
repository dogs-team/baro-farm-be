# 주문·결제·재고

프로그래머스 데브코스 프로젝트에서 주문, 토스 직접 결제, 재고 예약·확정·복구 흐름을 보존하는 리팩토링 저장소입니다.

## 서비스

| 책임 | Gradle 모듈 | Kubernetes 서비스 |
| --- | --- | --- |
| 주문 | `baro-order` | `baro-order` |
| 토스 결제 | `baro-payment` | `baro-payment` |
| 재고 | `product` | `product` |

세 서비스는 `baro-common`을 공유하고 MySQL과 Kafka를 사용합니다. 주문에서 재고 예약·취소는 내부 HTTP API를 호출하며 결제 승인·취소 결과는 Kafka로 전달합니다. 상세 범위는 [spec.md](spec.md)를 참고하세요.

## 빌드

Java 21과 Gradle Wrapper를 사용합니다.

```powershell
.\gradlew.bat :baro-order:bootJar :baro-payment:bootJar :product:bootJar
```
