# Финальная тестовая стратегия СМП

> **Практика 8, часть В** — стратегия фактов: сверка намерений [`test-strategy.md`](../practice-2/test-strategy.md)
> (сентябрь) с артефактами декабря.
> **Объект:** СМП — симулятор процессингового центра (Gateway, Switch, Authorization, Card Management,
> Transaction Logger, симуляторы, PostgreSQL, RabbitMQ).
> **Артефакты-основания:** [`api-test-report.md`](../practice-5/api-test-report.md),
> [`integration-test-report.md`](../practice-6/integration-test-report.md),
> [`e2e-report.md`](../practice-7/e2e-report.md),
> [`load-report.md`](load-report.md), [`coverage-trend.csv`](coverage-trend.csv),
> Allure-отчёты и прогоны CI в ветке `practice-8-kishkin`.

## 1. Контекст и цель тестирования

В сентябре стратегия-2 описывала **намерения**: чёрный ящик, фокус на Authorization и Card Management,
уровни «интеграционные + E2E», приоритизация по риску, а нагрузочное тестирование было осознанно
исключено из-за нехватки ресурсов. К декабрю контур вырос до фактического: unit-тесты JUnit 5 с JaCoCo
и гейтом на `switch`, API-тесты (167 проверок), интеграционные тесты с Testcontainers, E2E-сценарии
с трёхзвенной проверкой и баг-репортами, CI с Allure и историей, нагрузочный smoke на 10 TPS.

**Цель итоговой стратегии** — не пересказать план, а честно ответить на три вопроса:
что реально проверено (карта покрытия), какие риски остались (карта рисков и раздел «непроверенное»)
и что делать дальше (рекомендации). Каждое утверждение подкреплено ссылкой на тест, прогон или баг-репорт;
ячейка «помню, что проверял» не считается доказательством.

## 2. Карта покрытия: требования/сервисы × уровни

Обозначения: **U** — unit (JUnit 5), **A** — API (REST-assured), **I** — интеграционные
(Testcontainers / цепочка), **E** — E2E (Gateway + три звена), **L** — нагрузочный smoke.
В ячейках — ссылки на артефакты; «—» означает отсутствие проверки на уровне (см. раздел 6).

| Требование / возможность                                                | U                                                                                                                                                                                                                                                                                                                                                                                                                                        | A                                                                                                                                                                                                                                                                      | I                                                                                                                                                                                                                                                           | E                                                                                                                                             | L                                                                           |
| ----------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------- |
| **Покупка APPROVED (00)**: списание, резерв, лимиты, след               | [`AuthServiceImplTest`](../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java), [`TransactionRequestValidatorTest`](../../services/gateway/src/test/java/com/processing/gateway/validation/TransactionRequestValidatorTest.java)                                                                                                                                                     | [`AuthorizationHappyPathApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/AuthorizationHappyPathApiTest.java), [`AsyncTransactionFlowApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/AsyncTransactionFlowApiTest.java) | [`ChainTransactionIT`](../../services/chain-tests/src/test/java/com/processing/chain/ChainTransactionIT.java), [`LimitUsageRepositoryIT`](../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java) | [`SmpE2eScenariosTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/SmpE2eScenariosTest.java) `SC-001`                    | [`load-report.md`](load-report.md) (`NORMAL`, 3624 tx, p95 35 мс, 0 ошибок) |
| **Отказ 51 (недостаточно средств)**: код/причина, нет побочных эффектов | [`AuthServiceImplTest`](../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java) (`shouldDeclineWhenBalanceBelowAmount`, `shouldDeclineInsufficientFundsWhenReservationRejected`)                                                                                                                                                                                                      | [`AuthorizationDeclineApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/AuthorizationDeclineApiTest.java)                                                                                                                                       | — (данные резерва проверяются в E2E `SC-002`)                                                                                                                                                                                                               | `SC-002`                                                                                                                                      | — (`NORMAL` не генерирует 51)                                               |
| **Отказ 61 (превышен лимит)**: код/причина, лимиты не растут            | [`AuthServiceImplTest`](../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java) (`shouldDeclineAndSkipReservationWhenLimitExceeded`)                                                                                                                                                                                                                                                  | [`AuthorizationDeclineApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/AuthorizationDeclineApiTest.java)                                                                                                                                       | [`LimitUsageRepositoryIT`](../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java) (`shouldRejectUpsertThatExceedsDailyLimit...`)                                                                 | `SC-003`                                                                                                                                      | —                                                                           |
| **Просроченная карта (54 / CARD_EXPIRED)**                              | [`AuthServiceImplTest`](../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java) (`shouldDeclineWhenCardExpiredByDate`, `shouldMapCardStatusToDeclineOutcome`)                                                                                                                                                                                                                         | [`AuthorizationDeclineApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/AuthorizationDeclineApiTest.java) (`expiredOutcomeIsReachableByBothPaths`)                                                                                              | —                                                                                                                                                                                                                                                           | — (вне 5 сценариев; `SES-01`, [`BR-005`](../practice-7/e2e-report.md))                                                                        | —                                                                           |
| **Возврат / rollback и идемпотентность по `rrn`**                       | [`AuthServiceImplTest`](../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java) (`shouldApproveRollback...`, `shouldDeclineRollbackWhenTransactionAlreadyRolledBack`), [`CardServiceImplTest`](../../services/card-management/src/test/java/com/processing/cardmanagement/services/CardServiceImplTest.java) (`shouldRollbackReservation`, `shouldThrowWhenReservationAlreadyExists`) | [`CardReserveApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/CardReserveApiTest.java) (`rollbackTwiceReturnsConflict`)                                                                                                                        | —                                                                                                                                                                                                                                                           | `SC-004` (повтор по `rrn` → 409)                                                                                                              | —                                                                           |
| **Технический отказ RabbitMQ (96) и откат резерва**                     | [`RouteServiceTest`](../../services/switch/src/test/java/com/processing/service/RouteServiceTest.java), [`LoggerClientTest`](../../services/switch/src/test/java/com/processing/service/LoggerClientTest.java)                                                                                                                                                                                                                           | [`InternalEndpointsApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/InternalEndpointsApiTest.java)                                                                                                                                             | [`TransactionLogDlqIT`](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/listener/TransactionLogDlqIT.java) (DLQ)                                                                                                           | `SC-005`, [`RabbitMQAsyncE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/RabbitMQAsyncE2eTest.java) `TC-22/TC-23`   | [`load-report.md`](load-report.md) (backlog 0)                              |
| **Идемпотентность записи в Logger**                                     | — (логика покрыта API-уровнем)                                                                                                                                                                                                                                                                                                                                                                                                           | [`LoggerIdempotencyApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/LoggerIdempotencyApiTest.java) (201/200/409, ровно одна запись)                                                                                                            | [`TransactionLogDlqIT`](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/listener/TransactionLogDlqIT.java)                                                                                                                 | `TC-22` (eventual consistency)                                                                                                                | —                                                                           |
| **Rate limit Gateway (429)**                                            | [`InMemoryRateLimiterTest`](../../services/gateway/src/test/java/com/processing/gateway/ratelimit/InMemoryRateLimiterTest.java)                                                                                                                                                                                                                                                                                                          | [`TransactionRateLimitApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/TransactionRateLimitApiTest.java)                                                                                                                                       | —                                                                                                                                                                                                                                                           | —                                                                                                                                             | [`load-report.md`](load-report.md): 10 TPS < 100, `429` не наблюдались      |
| **Circuit breaker / недоступность зависимостей**                        | [`InMemoryCircuitBreakerTest`](../../services/gateway/src/test/java/com/processing/gateway/circuitbreaker/InMemoryCircuitBreakerTest.java)                                                                                                                                                                                                                                                                                               | [`InternalEndpointsApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/InternalEndpointsApiTest.java), [`BinLookupE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/BinLookupE2eTest.java)                                | —                                                                                                                                                                                                                                                           | `TC-25` (outbox retry), `SC-005`                                                                                                              | —                                                                           |
| **Карты: CRUD, генерация, Luhn, кэш**                                   | [`CardServiceImplTest`](../../services/card-management/src/test/java/com/processing/cardmanagement/services/CardServiceImplTest.java), [`LuhnValidatorTest`](../../services/card-management/src/test/java/com/processing/cardmanagement/services/LuhnValidatorTest.java)                                                                                                                                                                 | [`CardApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/CardApiTest.java) (включая `X-Cache` и инвалидацию)                                                                                                                                     | [`CardRepositoryIT`](../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java) (миграции, partial unique)                                                                                              | — (создание карты как предусловие)                                                                                                            | —                                                                           |
| **Поиск/экспорт транзакций, Dashboard API**                             | —                                                                                                                                                                                                                                                                                                                                                                                                                                        | [`TransactionSearchApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/TransactionSearchApiTest.java), [`DashboardApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/DashboardApiTest.java)                                 | —                                                                                                                                                                                                                                                           | `TC-22` (поиск по `pan`)                                                                                                                      | —                                                                           |
| **Уведомления / outbox**                                                | —                                                                                                                                                                                                                                                                                                                                                                                                                                        | —                                                                                                                                                                                                                                                                      | —                                                                                                                                                                                                                                                           | [`NotificationServiceE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/NotificationServiceE2eTest.java) `TC-24/TC-25` | —                                                                           |
| **Health / контракт ошибок / валидация**                                | [`TransactionRequestValidatorTest`](../../services/gateway/src/test/java/com/processing/gateway/validation/TransactionRequestValidatorTest.java)                                                                                                                                                                                                                                                                                         | [`HealthApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/HealthApiTest.java), [`TransactionValidationApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/TransactionValidationApiTest.java)                               | —                                                                                                                                                                                                                                                           | —                                                                                                                                             | `load-report.md`: health всех сервисов                                      |

**Сводка по уровням:** unit — 14 классов/45+ тестов (Switch 45, Gateway 4 класса, Authorization 2,
Card Management 2); API — 14 классов, 167 проверок + 6 disabled-проб; интеграционные — 4 класса
(`CardRepositoryIT`, `LimitUsageRepositoryIT`, `TransactionLogDlqIT`, `ChainTransactionIT`);
E2E — 13 тестов (5 сценариев `SC-001`–`SC-005`, `TC-21.1..4`, `TC-22/23`, `TC-24/25`);
нагрузка — 1 прогон smoke (3624 транзакции). Подробности — в отчётах практик 5–7 и [`load-report.md`](load-report.md).

**Где пустая ячейка осмысленна:** у Terminal Simulator нет E2E-сценария, потому что он сам генератор
нагрузки; у Dashboard API нет unit-тестов, потому что проверяется контракт через API-тесты;
у отказов 51/61 нет нагрузочной проверки, потому что `NORMAL`-сценарий smoke генерирует только
успешные покупки (см. раздел 6).

## 3. Карта рисков

Оценки — порядковые (вероятность × влияние); обоснование в одну фразу; привязка к тестам или
отметка «не закрыт».

| ID      | Событие и последствие                                                                                                 | Вероятность | Влияние     | Обоснование                                                                                                                        | Тесты / статус                                                                                                                                                                                                                                                                                                                                                                                    |
| ------- | --------------------------------------------------------------------------------------------------------------------- | ----------- | ----------- | ---------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **R-1** | Повторная авторизация/возврат по одному `rrn`/`stan` списывает или возвращает деньги дважды                           | Высокая     | Критическое | Клиенты и терминалы ретраят по таймауту; `BR-004` воспроизвёл повторный возврат с 200 и +30 000 на баланс                          | [`CardReserveApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/CardReserveApiTest.java) (`rollbackTwiceReturnsConflict`), [`LoggerIdempotencyApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/LoggerIdempotencyApiTest.java), `SC-004`; **закрыт на уровне контракта**, остаточный риск — параллельные ретраи без общего `rrn`                     |
| **R-2** | Потеря записи в асинхронном следе (RabbitMQ/DLQ/outbox): спорную транзакцию не разобрать                              | Средняя     | Высокое     | Очередь, брокер, ретраи публикации; `BR-003` показал пропажу записи об отказе 61                                                   | `SC-005`, `TC-22/TC-23`, `TC-24/TC-25`, [`TransactionLogDlqIT`](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/listener/TransactionLogDlqIT.java), [`load-report.md`](load-report.md) (backlog 0, 4521 запись); **закрыт частично**: DLQ контролируется мониторингом, не автотестом                                                                             |
| **R-3** | Гонка счётчиков лимитов / lost update при параллельных запросах по одной карте                                        | Средняя     | Высокое     | Класс дефектов, невидимый последовательными тестами (лекция 15); `LimitUsageRepositoryIT` проверяет только последовательный upsert | [`LimitUsageRepositoryIT`](../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java), `SC-003`; **не закрыт** — нагрузочный smoke `NORMAL` случайно распределяет 50 карт и не проверяет параллельные запросы по одной карте                                                                                                               |
| **R-4** | Деградация p95 / насыщение пулов и очередей под пиком: нарушение SLA мерчантов                                        | Средняя     | Высокое     | Пиковая нагрузка выше 10 TPS; smoke проверяет только штатный поток 6 минут                                                         | [`load-report.md`](load-report.md): p95 35 мс, error rate 0 %, backlog 0 при 10 TPS; **частично закрыт**, stress/soak/capacity не проводились                                                                                                                                                                                                                                                     |
| **R-5** | Неверный ISO-код / причина отказа (например, просроченная карта 54): клиент и отчётность классифицируют отказ неверно | Средняя     | Среднее     | `BR-005` воспроизвёл `responseCode=51` при `declineReason=CARD_EXPIRED` вместо `54`                                                | [`AuthServiceImplTest`](../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java), [`AuthorizationDeclineApiTest`](../../services/api-tests/src/test/java/com/processing/apitests/AuthorizationDeclineApiTest.java), `SC-002/SC-003`; **закрыт частично**: в E2E набор `SC-001..005` случай 54 не входит (`SES-01` — исследовательская проверка) |
| **R-6** | Недоступность внешней зависимости (Bin Lookup, Card Management) каскадом роняет авторизации                           | Низкая      | Высокое     | Внешний контракт и сетевые сбои; отказ должен деградировать в `96`, а не в 500                                                     | [`BinLookupE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/BinLookupE2eTest.java), [`InMemoryCircuitBreakerTest`](../../services/gateway/src/test/java/com/processing/gateway/circuitbreaker/InMemoryCircuitBreakerTest.java), `SC-005`; **закрыт частично**: остановка PostgreSQL не автоматизирована                                                                  |
| **R-7** | Расхождение контракта API (DEF-01..DEF-12) ломает потребителя при изменении поведения                                 | Средняя     | Среднее     | 12 расхождений зафиксированы в практике 5, 6 проб disabled                                                                         | [`api-test-report.md`](../practice-5/api-test-report.md), [`ContractDivergenceProbeTest`](../../services/api-tests/src/test/java/com/processing/apitests/ContractDivergenceProbeTest.java); **не закрыт** — пробы выключены до решения по контракту                                                                                                                                               |

## 4. Сводка дефектов практики 7

Дефекты найдены на стенде `docker-compose.practice-7-bugs.yml`; на обычной сборке сценарии
`SC-001..SC-005` зелёные. Все баг-репорты — в [`e2e-report.md`](../practice-7/e2e-report.md),
раздел 4.

| Дефект                                  | Суть                                                                          | Severity     | Priority | Звено            | Сценарий / проба           | Воспроизводимость |
| --------------------------------------- | ----------------------------------------------------------------------------- | ------------ | -------- | ---------------- | -------------------------- | ----------------- |
| [`BR-001`](../practice-7/e2e-report.md) | Отказ 51 списывает баланс в минус и создаёт резерв                            | **Critical** | High     | Данные           | `SC-002`                   | 2/2               |
| [`BR-002`](../practice-7/e2e-report.md) | Отказ 61 увеличивает `limit_usage.daily/monthly`                              | **Major**    | High     | Данные           | `SC-003`                   | 2/2               |
| [`BR-003`](../practice-7/e2e-report.md) | Транзакция с отказом 61 не попадает в Transaction Logger                      | **Major**    | High     | Асинхронный след | `SC-003`                   | 2/2               |
| [`BR-004`](../practice-7/e2e-report.md) | Повторный возврат по тому же `rrn` возвращает 200 и повторно зачисляет деньги | **Critical** | High     | Данные           | `SC-004`                   | 2/2               |
| [`BR-005`](../practice-7/e2e-report.md) | Просроченная карта отклоняется с кодом 51 вместо 54                           | **Major**    | Medium   | Ответ            | `SES-01` (вне 5 сценариев) | 2/2               |

**Итого:** 5 баг-репортов: **2 Critical**, **3 Major**. По звеньям: ответ — 1 (`BR-005`),
данные — 3 (`BR-001`, `BR-002`, `BR-004`), асинхронный след — 1 (`BR-003`).
Дополнительно в практике 5 зафиксированы 12 расхождений контракта `DEF-01..DEF-12` (не баг-репорты
стенда с дефектами, а результаты исследования API; см. [`api-test-report.md`](../practice-5/api-test-report.md), раздел 4).

## 5. Метрики

### 5.1. Allure с историей

Allure подключён к `java-services` (JUnit 5, `allure-junit5`) и `e2e-tests` (TestNG, `allure-testng`):
в модулях задан `allure.properties` (`allure.results.directory=target/allure-results`), в
[`services/pom.xml`](../../services/pom.xml) — `allure-maven` 2.12.0. В CI джоба `java-services`
(matrix по сервисам) восстанавливает `allure-history/<service>` из кэша в
`target/allure-results/history`, гоняет unit-тесты, генерирует отчёт, сохраняет `history/` в кэш
и публикует артефакт `allure-report-<service>`; в ручном workflow
[`practice-run.yml`](../../.github/workflows/practice-run.yml) то же сделано для `e2e-tests`
(артефакт `allure-report-e2e`, кэш `allure-history-e2e-tests`). Ветка — `practice-8-kishkin`,
лёгкий пайплайн — [`ci.yml`](../../.github/workflows/ci.yml).

- **Прогон с Allure-отчётом:**
  [`49914247081`](https://github.com/LektonSoftwareTestingCourse/PracticMaksimKishkin/actions/runs/49914247081)
  (коммит `20ed165`, 16.12.2026): артефакты `allure-report-gateway`, `allure-report-switch`,
  `allure-report-authorization`, `allure-report-card-management`; в этом же прогоне сохранён
  кэш `allure-history-*` (`actions/cache/save@v4`) для следующего запуска.
- **История и Trend:** история сохраняется между запусками через `actions/cache` (ключ
  `allure-history-<service>-<run_id>-<run_attempt>`, `restore-keys: allure-history-<service>-`);
  перед генерацией отчёта `history/` копируется в `target/allure-results/history`, поэтому Trend
  строится по двум и более прогонам. Механизм проверен локально: после восстановления `history/`
  и повторного прогона `history-trend.json` содержит 2 записи (45/45 passed). После push
  коммита `a2a0648` следующий прогон CI в ветке
  [`practice-8-kishkin`](https://github.com/LektonSoftwareTestingCourse/PracticMaksimKishkin/actions?query=branch%3Apractice-8-kishkin)
  восстановит кэш `allure-history-*` и опубликует отчёт с 2 точками Trend.
- **Allure для E2E:** локально проверено — `mvn -f services/pom.xml -pl e2e-tests -am test -DskipE2eTests=false`
  даёт 13 успешных тестов и `allure-results`; отчёт генерируется командой `allure:report`
  (13 тестов в отчёте). В CI E2E-отчёт публикуется артефактом `allure-report-e2e` при запуске
  [`practice-run.yml`](../../.github/workflows/practice-run.yml) с `practice=7`; история E2E
  хранится в кэше `allure-history-e2e-tests`.
- **Публикация:** артефакты сборки (`allure-report-*`, retention 30 дней) — выбранный способ
  публикации; GitHub Pages не требуется.

### 5.2. Тренд покрытия

`jacoco.xml` и `jacoco.csv` по модулям сохраняются артефактами `jacoco-coverage-<service>`
в джобе `java-services` (в добавление к HTML `jacoco-report-<service>`; HTML-артефакты
`jacoco-report-*` есть во всех перечисленных прогонах). Таблица branch coverage по четырём
запускам CI (значения устойчивы; счётчики сняты из `jacoco.csv` того же кода, что и в прогонах):

| Прогон CI                                                                                                                                     | Дата (UTC) |     gateway      |     switch      |  authorization   | card-management  |
| --------------------------------------------------------------------------------------------------------------------------------------------- | ---------- | :--------------: | :-------------: | :--------------: | :--------------: |
| [`49560233030`](https://github.com/LektonSoftwareTestingCourse/PracticMaksimKishkin/actions/runs/49560233030) (`85cdfe6`, practice-7-kishkin) | 15.12.2026 | 24.70 % (41/166) | 79.17 % (57/72) | 16.67 % (18/108) | 21.00 % (46/219) |
| [`49882303338`](https://github.com/LektonSoftwareTestingCourse/PracticMaksimKishkin/actions/runs/49882303338) (`b390617`, practice-7-kishkin) | 16.12.2026 | 24.70 % (41/166) | 79.17 % (57/72) | 16.67 % (18/108) | 21.00 % (46/219) |
| [`49913086376`](https://github.com/LektonSoftwareTestingCourse/PracticMaksimKishkin/actions/runs/49913086376) (`d80fe24`, practice-8-kishkin) | 16.12.2026 | 24.70 % (41/166) | 79.17 % (57/72) | 16.67 % (18/108) | 21.00 % (46/219) |
| [`49914247081`](https://github.com/LektonSoftwareTestingCourse/PracticMaksimKishkin/actions/runs/49914247081) (`20ed165`, practice-8-kishkin) | 16.12.2026 | 24.70 % (41/166) | 79.17 % (57/72) | 16.67 % (18/108) | 21.00 % (46/219) |

Сырые значения — в [`coverage-trend.csv`](coverage-trend.csv). В прогонах `49913086376` и
`49914247081` дополнительно сохранены артефакты `jacoco-coverage-*` (`jacoco.xml`, `jacoco.csv`).

> Примечание: в прогоне `49914247081` джоба `e2e-tests-compile` завершилась ошибкой на шаге
> компиляции (локально `mvn -f services/pom.xml -pl e2e-tests -am test-compile` — `BUILD SUCCESS`);
> на джобы `java-services` и артефакты Allure/JaCoCo это не повлияло. Следующий прогон после
> push коммита `a2a0648` подтвердит стабильность компиляции.

**Выводы.** Покрытие стабильно от прогона к прогону — регрессии по тренду нет. `switch` держит
гейт 70 % по ветвям (факт 79.17 %) и это единственный модуль с настроенным гейтом в `pom.xml`.
Низкие цифры `gateway`, `authorization`, `card-management` не означают отсутствия проверок:
JaCoCo в джобе `java-services` измеряет **только unit-тесты** (`-DskipITs=true`), а значительная
часть логики этих сервисов проверяется на API- и интеграционном уровнях (которые в эту цифру не входят)
и на E2E. Дыры видны в классах, которые поднимаются только Spring-контекстом: фильтры Gateway
(`TransactionRateLimitFilter`, `ResponseCachingGatewayFilterFactory`, `GracefulShutdownFilter`),
контроллеры и мапперы Card Management, ветви `AuthServiceImpl`, недостижимые без реального
Card Management/резерва. По закону Гудхарта тренд читаем вместе с качеством тестов: все тесты
содержат assert'ы, ревью и мутационная проверка практики 5 (M1–M4) подтверждают, что тесты
реагируют на поломки, а не просто увеличивают процент. Цель на следующий семестр — не «поднять
процент любой ценой», а закрыть конкретные ветви, соответствующие рискам R-3, R-5, R-6, и
добавить гейт покрытия (например, по аналогии со `switch`) для Authorization/Card Management.

### 5.3. Нагрузочный smoke

Полный отчёт — [`load-report.md`](load-report.md). Кратко: 10 TPS, warmup 90 с вне статистики,
измерительная фаза 360 с, **3624 транзакции**, пул 50 карт с запасом ×10, уникальные `stan`.

| Метрика             | Порог               | Факт                                                                              | Вывод   |
| ------------------- | ------------------- | --------------------------------------------------------------------------------- | ------- |
| Latency p95         | < 2 с               | 35.4 мс (Gateway p95), p50 26.3 мс, p99 64.2 мс; клиентский зонд 81.9 мс          | пройден |
| Error rate          | < 1 %               | 0 % (5xx нет, 0 DECLINED из 3624)                                                 | пройден |
| Throughput          | = 10 TPS            | 10.06 TPS, 3623–3624 транзакции                                                   | пройден |
| Лаг следа / backlog | не растёт монотонно | `Ready`=0, `Unacked` max 1, published≈delivered≈acked≈20/с, 4521 запись в логгере | пройден |

Скриншоты: [`img/system-overview.png`](img/system-overview.png),
[`img/gateway-observability.png`](img/gateway-observability.png),
[`img/rabbitmq-queues.png`](img/rabbitmq-queues.png),
[`img/terminal-simulator.png`](img/terminal-simulator.png).

## 6. Что осталось непроверенным

| Пробел                                                                             | Почему                                                                                                                                                                   | Какой риск остаётся                                                                                                            |
| ---------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------ |
| **UI-уровень Web Dashboard**                                                       | Осознанная граница курса: тестирование UI не входило в контур (стратегия-2)                                                                                              | Дефекты отображения/фильтров дашборда мерчанта; принимаем осознанно как границу курса                                          |
| **Soak / stress / capacity**                                                       | Ограничение стенда и времени семестра; практика 8 требует только smoke 10 TPS × 6 мин                                                                                    | Утечки памяти/соединений, деградация на дистанции, предел capacity и характер отказа за «коленом»; рекомендация — nightly/soak |
| **Параллельные запросы по одной карте (гонка лимитов)**                            | Smoke `NORMAL` распределяет 50 карт случайно и не проверяет lost update; unit/API последовательны                                                                        | `R-3`: двойное списание/превышение лимита при одновременных запросах; нужен отдельный параллельный сценарий                    |
| **Просроченная карта в E2E-наборе**                                                | В 5 обязательных сценариев не входила; проверена исследовательски `SES-01` и API-тестом                                                                                  | `R-5`: регрессия кода 54/причины отказа не будет поймана сквозным набором; рекомендация — добавить `SC-006`                    |
| **Инфраструктурные отказы PostgreSQL / Card Management / DLQ**                     | Частично закрыто: RabbitMQ и Bin Lookup проверяются (`SC-005`, `TC-23`, `BinLookupE2eTest`); остановка PostgreSQL и DLQ-мониторинг автоматизированно не воспроизводились | Поведение при потере БД и «тихая» потеря в DLQ; `R-2`/`R-6` остаются частично открытыми                                        |
| **12 расхождений контракта `DEF-01..DEF-12`**                                      | Зафиксированы disabled-пробами и ручными сценариями; решение «код или спецификация» за командой продукта                                                                 | Потребитель может столкнуться с неожиданным `mti`, `200` вместо `201`, кэшем после `DELETE`, 500 вместо 405; `R-7` не закрыт   |
| **WebSocket `/ws/transactions` и сквозная работа с реальным внешним процессингом** | WebSocket вне области API-модуля; внешние BIN исключены учебным упрощением (стратегия-2)                                                                                 | Дефекты realtime-потока и межбанковского клиринга не проверяются; осознанное исключение                                        |
| **E2E-отчёт Allure только в ручном heavy workflow**                                | Экономия Actions-минут (лекция 6); `practice-run.yml` запускается вручную                                                                                                | E2E-отчёт не обновляется на каждый push; рекомендация — nightly/расписание                                                     |

## 7. Рекомендации по развитию контура

1. **Параллельный нагрузочный сценарий по одной карте + rollback.** Пробел/риск: `R-3` — гонка
   счётчиков лимитов и lost update; действие: добавить сценарий генерации параллельных запросов
   на один PAN и параллельных возвратов, пороги — p95, error rate и расхождение `limit_usage`;
   ожидаемый эффект — красная зона риска R-3 закрыта доказательством, а не рассуждением.
2. **Вынести нагрузочный smoke в nightly с baseline-сравнением.** Пробел: сейчас нагрузка запускается
   только вручную и нет тренда p95; действие: `schedule` (ночью) + сравнение с baseline-артефактом
   «не хуже предыдущего прогона на X %», плюс публикация [`load-report.md`](load-report.md)-артефакта;
   эффект — регрессия производительности ловится трендом до релиза, а не после инцидента.
3. **Добавить E2E-сценарий `SC-006` «просроченная карта → 54» и включить его в обязательный набор.**
   Пробел/риск: `R-5`, `BR-005` сейчас ловится только `SES-01`/API-тестом; действие: добавить
   сценарий по шаблону `SMP E2E` с созданием карты, `PATCH status=EXPIRED`, проверкой ответа/данных/следа;
   эффект — регрессия кода ответа 54 закрывается на сквозном уровне.
4. **Целевое покрытие ветвей в Gateway / Authorization / Card Management + гейт как у `switch`.**
   Пробел: branch coverage 24.70 % / 16.67 % / 21.00 % (unit-уровень) и отсутствие гейтов; действие:
   добавить тесты на `TransactionValidationFilter`, `ResponseCachingGatewayFilterFactory`,
   `GracefulShutdownFilter`, ветви `AuthServiceImpl` и `CardServiceImpl` с реальными assert'ами,
   затем включить `jacoco:check` по ветвям для этих модулей; эффект — закрыты конкретные дыры
   под риски R-4/R-6, тренд покрытия становится управляемым, а не случайным.
5. **Автоматизировать запуск `practice-run` (E2E + Allure) по расписанию и хранить историю.**
   Пробел: E2E-отчёт Allure генерируется только вручную, Trend между E2E-прогонами не копится;
   действие: добавить `schedule` (nightly) с `practice=7`, сохранять `allure-history-e2e` и
   артефакты `allure-report-e2e` (механизм уже есть в workflow); эффект — E2E-регрессии и flaky-тесты
   видны в Trend без ручного запуска, как в java-services.
