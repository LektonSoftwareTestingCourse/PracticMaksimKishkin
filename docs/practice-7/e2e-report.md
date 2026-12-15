# E2E-отчёт: СМП

> **Практика 7** — E2E-сценарии и баг-репорты
> **Модуль тестов:** [`services/e2e-tests`](../../services/e2e-tests)
> **Базовый класс:** [`E2eTestBase.java`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/E2eTestBase.java)
> **Сценарии:** [`SmpE2eScenariosTest.java`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/SmpE2eScenariosTest.java)
> **Сборка с дефектами:** [`docker-compose.practice-7-bugs.yml`](../../docker-compose.practice-7-bugs.yml)

## 1. Summary

| Всего сценариев | Пройдено (обычная сборка) | Упало (сборка с дефектами) | Оформлено баг-репортов |
| :-------------: | :-----------------------: | :------------------------: | :--------------------: |
|        5        |             5             |             3              |           5            |

* **Набор:** 5 сценариев (`SC-001`–`SC-005`), каждый проходит через Gateway (`http://localhost:8080`), проверяет три звена (ответ, состояние данных, асинхронный след), создаёт собственные данные (`POST /api/cards`), использует уникальные `stan`, `terminalId`, `merchantId` и ожидания только через Awaitility (`Thread.sleep` в наборе отсутствует).
* **Обычная сборка:** `mvn -f services/pom.xml -pl e2e-tests -am test -DskipE2eTests=false` — **BUILD SUCCESS** по сценариям практики (5/5, 0 падений, ~55 с). После восстановления ранее существовавших тестов модуля полный прогон `e2e-tests` — `Tests run: 13, Failures: 0, Errors: 0, Skipped: 0`. Повторный прогон также зелёный.
* **Сборка с дефектами:** по пяти сценариям практики — `Failures: 3` из 5: упали `SC-002`, `SC-003`, `SC-004`; `SC-001` и `SC-005` прошли. Разобрано 4 дефекта из 5 внесённых; пятый дефект (код просроченной карты) выявлен отдельной исследовательской проверкой `SES-01` и оформлен как `BR-005`.
* **Возврат на обычную сборку:** после `docker compose down -v` и `docker compose up -d` набор снова зелёный (5/5).

### CI и запуск

* Джоб **`e2e-tests`** в [`.github/workflows/practice-run.yml`](../../.github/workflows/practice-run.yml) (workflow_dispatch, параметр `practice`: `7` или `5`):
  * `docker compose build`;
  * `docker compose up -d --wait --wait-timeout 300` — ожидание health-check сервисов без фиксированных пауз;
  * контрольная проверка готовности Gateway: `curl --retry 60 --retry-delay 2 --retry-connrefused --retry-all-errors --fail --silent http://localhost:8080/health` (без `sleep`);
  * `mvn -f services/pom.xml -pl e2e-tests -am test -DskipE2eTests=false`;
  * выгрузка `surefire-reports` артефактом.
* Лёгкий джоб `e2e-tests-compile` в [`.github/workflows/ci.yml`](../../.github/workflows/ci.yml): checkstyle + `test-compile` модуля `e2e-tests` без поднятия стека.
* Страница запусков workflow: <https://github.com/LektonSoftwareTestingCourse/PracticMaksimKishkin/actions/workflows/practice-run.yml>. При приёмке прогон демонстрируется живым запуском команды выше либо запуском workflow с параметром `practice=7`.

---

## 2. Сценарии

Все сценарии реализованы в `SmpE2eScenariosTest`. Общие проверки и фабрики данных — в `E2eTestBase`.

### SC-001: Покупка APPROVED

* **Шаги:** создать карту `ACTIVE` (`POST /api/cards`, BIN `400000`, баланс 100 000, лимиты 500 000 / 5 000 000); отправить `POST /api/transactions` с `mti=0100`, суммой 30 000, уникальными `stan`, `terminalId`, `merchantId`.
* **Звено 1 (ответ):** HTTP 200, `status=APPROVED`, `responseCode=00`, `rrn` — 12 цифр, `authCode` — 6 символов.
* **Звено 2 (данные):** `GET /api/cards/{pan}` → `availableBalance=70000`; в БД один резерв `RESERVED` на 30 000; `limit_usage.daily_amount` и `monthly_amount` равны 30 000.
* **Звено 3 (след):** запись `APPROVED` с тем же `rrn` находится через `GET /api/transactions/search?pan=...`; в Notification Service есть событие `CardServiceReserveEvent` с `pan` и `rrn`.
* **Результат:** обычная сборка — **PASS**; сборка с дефектами — **PASS**.

### SC-002: Отказ 51 (недостаточно средств)

* **Шаги:** создать карту с балансом 10 000; отправить авторизацию на сумму 20 000.
* **Звено 1 (ответ):** HTTP 200, `status=DECLINED`, `responseCode=51`, `declineReason=INSUFFICIENT_FUNDS`, `rrn` и `authCode` — `null`.
* **Звено 2 (данные):** `availableBalance` остаётся 10 000; резерв не создан; записи `limit_usage` нет (дневной и месячный счётчики равны 0).
* **Звено 3 (след):** у логгера есть запись `DECLINED` с причиной `INSUFFICIENT_FUNDS`.
* **Результат:** обычная сборка — **PASS**; сборка с дефектами — **FAIL** (звено 2: баланс стал `-10000`, появился резерв на 20 000, `limit_usage` вырос до 20 000).

### SC-003: Отказ 61 (превышен лимит)

* **Шаги:** создать карту с балансом 500 000 и дневным лимитом 100 000; отправить авторизацию на сумму 150 000 (сумма меньше баланса, но больше дневного лимита).
* **Звено 1 (ответ):** HTTP 200, `status=DECLINED`, `responseCode=61`, `declineReason=EXCEEDS_AMOUNT_LIMIT`.
* **Звено 2 (данные):** баланс остаётся 500 000; резерв не создан; `limit_usage` отсутствует (дневной и месячный счётчики равны 0).
* **Звено 3 (след):** у логгера есть запись `DECLINED` с причиной `EXCEEDS_AMOUNT_LIMIT`.
* **Результат:** обычная сборка — **PASS**; сборка с дефектами — **FAIL** (звено 2: `limit_usage` стал 150 000 / 150 000; звено 3: запись у логгера отсутствует).

### SC-004: Возврат и идемпотентность

* **Шаги:** создать карту с балансом 100 000; выполнить покупку на 30 000 (`APPROVED`, получить `rrn`); выполнить `POST /api/cards/{pan}/rollback` с телом `{rrn, pan, amount=30000}`; повторить тот же запрос без изменений.
* **Звено 1 (ответ):** первая покупка — `APPROVED`; первый возврат — HTTP 200 с `availableBalance=100000`; повторный возврат — HTTP 409.
* **Звено 2 (данные):** после возврата баланс 100 000, резерв `ROLLED_BACK`, запись возврата одна на 30 000; после повтора баланс не меняется, вторая запись возврата не создаётся.
* **Звено 3 (след):** запись покупки `APPROVED` доступна логгеру; в Notification Service есть событие `CardServiceRollbackEvent` с `pan` и `rrn`.
* **Результат:** обычная сборка — **PASS**; сборка с дефектами — **FAIL** (повторный возврат вернул 200, баланс стал 130 000, записей возврата — 2).

### SC-005: Технический — отказ публикации в RabbitMQ

* **Подготовка отказа:** остановлен контейнер `smp-rabbitmq` (`docker stop smp-rabbitmq`), после сценария в `finally` выполняется `docker start` и ожидание готовности порта 5672 через Awaitility.
* **Шаги:** создать карту с балансом 100 000; при остановленном RabbitMQ отправить `POST /api/transactions` на 30 000.
* **Звено 1 (ответ):** HTTP 200, `status=DECLINED`, `responseCode=96`, `declineReason=System error`, `rrn` и `authCode` — `null`.
* **Звено 2 (данные):** `availableBalance` восстановлен до 100 000; резерв переведён в `ROLLED_BACK`; создана одна запись возврата на 30 000.
* **Звено 3 (след):** записи о транзакции у логгера нет (`GET /api/transactions/search?pan=...` не находит `stan` в течение окна ожидания Awaitility).
* **Результат:** обычная сборка — **PASS**; сборка с дефектами — **PASS**.

---

## 3. Прогон против сборки с дефектами

Команды:

```bash
docker compose down -v
docker compose -f docker-compose.yaml -f docker-compose.practice-7-bugs.yml up -d
mvn -f services/pom.xml -pl e2e-tests -am test -DskipE2eTests=false
```

Результат: упали 3 сценария из 5, 0 ошибок; падения разобраны по звеньям.

| Проверка                                       | Сценарий            | Звено            |                         Ожидали                          | Получили                                                                           |
| ---------------------------------------------- | ------------------- | ---------------- | :------------------------------------------------------: | ---------------------------------------------------------------------------------- |
| Недостаток средств не меняет состояние         | SC-002              | Данные           | `availableBalance=10000`, резервов 0, `limit_usage` пуст | `availableBalance=-10000`, резерв `RESERVED` на 20000, `limit_usage` 20000 / 20000 |
| Отказ 61 не меняет счётчики лимитов            | SC-003              | Данные           |              `limit_usage` пуст, счётчики 0              | `limit_usage` 150000 / 150000                                                      |
| Отказ 61 фиксируется в логгере                 | SC-003              | Асинхронный след |        запись `DECLINED` / `EXCEEDS_AMOUNT_LIMIT`        | `GET /api/transactions/search` → `{"total":0,"transactions":[]}`                   |
| Повторный возврат по тому же `rrn` отклоняется | SC-004              | Данные           |      HTTP 409, баланс 100000, одна запись возврата       | HTTP 200, баланс 130000, две записи возврата                                       |
| Код просроченной карты                         | SES-01 (вне набора) | Ответ            |     `responseCode=54`, `declineReason=CARD_EXPIRED`      | `responseCode=51`, `declineReason=CARD_EXPIRED`                                    |

---

## 4. Баг-репорты

### BR-001: Авторизация при недостатке средств (код 51) списывает баланс и создаёт резерв

* **ID:** `BR-001`
* **Заголовок:** Авторизация при недостатке средств с ответом 51 уменьшает `availableBalance` и создаёт резерв на сумму операции.
* **Шаги.**
    1. Поднять стенд `practice-7-bugs`, дождаться готовности сервисов.
    2. Создать карту: `POST /api/cards` с `bin=400000`, `cardholderName=BUG USER ONE`, `currencyCode=643`, `dailyLimit=500000`, `monthlyLimit=5000000`, `initialBalance=10000`. Полученный `pan=4000006025146134`.
    3. Отправить `POST /api/transactions`: `mti=0100`, `stan=111111`, `pan=4000006025146134`, `processingCode=000000`, `amount=20000`, `currencyCode=643`, `transmissionDateTime` — текущее время UTC, `terminalId=TBUG0001`, `terminalType=POS`, `merchantId=MERCH0000000001`, `mcc=5411`, `acquirerId=ACQ001`.
    4. Зафиксировать ответ Gateway.
    5. Запросить состояние карты `GET /api/cards/4000006025146134`.
    6. Запросить в БД строки `reservations` и `limit_usage` по PAN.
* **Ожидалось:** HTTP 200, `status=DECLINED`, `responseCode=51`, `declineReason=INSUFFICIENT_FUNDS`; `availableBalance` остаётся 10 000; резерв не создаётся; `limit_usage` не изменяется (требование проверки достаточности средств до резервирования, `docs/api-spec.md`, код ответа 51 — Insufficient Funds).
* **Получено:** ответ `{"mti":"0100","stan":"111111","rrn":null,"authCode":null,"responseCode":"51","status":"DECLINED","declineReason":"INSUFFICIENT_FUNDS","processingTimeMs":43}`; `GET /api/cards/...` вернул `availableBalance: -10000`; в БД: `reservations` — `pan=4000006025146134, rrn=634900000004, reservation_amount=20000, status=RESERVED`; `limit_usage` — `daily_amount=20000.00, monthly_amount=20000.00`.
* **Доказательства:** тело ответа Gateway (выше), снимок карты (`availableBalance=-10000`), строки БД `reservations` и `limit_usage`; идентификаторы: `pan=4000006025146134`, `stan=111111`, `rrn=634900000004`, время операции 2026-12-15T11:05:49Z.
* **Severity:** Critical — при отказе по недостатку средств баланс уходит в минус и создаётся резерв, то есть возникает финансовое обязательство, которого быть не должно.
* **Priority:** High — дефект затрагивает целостность денежных данных и должен быть исправлен до выпуска.
* **Связи:** требование проверки достаточности средств и отсутствия побочных эффектов при отказе (ТЗ Authorization / Card Management, `docs/api-spec.md`, коды ответов ISO 8583), сценарий `SC-002`.
* **Воспроизводимость:** 2 раза из 2 (прогон набора на `practice-7-bugs` и повторный ручной прогон по шагам).

### BR-002: Отказ 61 (превышен лимит) изменяет счётчики `limit_usage`

* **ID:** `BR-002`
* **Заголовок:** Отказ по превышению лимита с ответом 61 увеличивает `limit_usage.daily_amount` и `monthly_amount`, хотя транзакция отклонена.
* **Шаги.**
    1. Поднять стенд `practice-7-bugs`.
    2. Создать карту `POST /api/cards`: `bin=400000`, `cardholderName=BUG USER TWO`, `currencyCode=643`, `dailyLimit=100000`, `monthlyLimit=5000000`, `initialBalance=500000`; `pan=4000004591517408`.
    3. Отправить `POST /api/transactions` с суммой 150 000 (больше дневного лимита, меньше баланса), `stan=222222`, `terminalId=TBUG0002`.
    4. Зафиксировать ответ Gateway и `GET /api/cards/{pan}`.
    5. Проверить БД `limit_usage` по PAN.
* **Ожидалось:** HTTP 200, `status=DECLINED`, `responseCode=61`, `declineReason=EXCEEDS_AMOUNT_LIMIT`; баланс не изменился; счётчики лимитов не увеличены, записи `limit_usage` нет (требование атомарного списания лимита только для одобренной операции, ТЗ Authorization, код 61 — Exceeds Amount Limit).
* **Получено:** ответ `{"mti":"0100","stan":"222222","rrn":null,"authCode":null,"responseCode":"61","status":"DECLINED","declineReason":"EXCEEDS_AMOUNT_LIMIT","processingTimeMs":22}`; баланс 500 000 (не изменился); в БД `limit_usage`: `pan=4000004591517408, daily_amount=150000.00, monthly_amount=150000.00`.
* **Доказательства:** тело ответа Gateway, снимок карты (`availableBalance=500000`), строка БД `limit_usage`; идентификаторы: `pan=4000004591517408`, `stan=222222`, время операции 2026-12-15T11:05:50Z.
* **Severity:** Major — отклонённые операции расходуют лимит, из-за чего последующие корректные операции клиента будут отклоняться по коду 61.
* **Priority:** High — влияет на доступность основной операции клиента; исправление нужно в ближайшем релизе.
* **Связи:** требование изменения `limit_usage` только для одобренной авторизации (ТЗ Authorization, `docs/api-spec.md`, код 61), сценарий `SC-003`.
* **Воспроизводимость:** 2 раза из 2 (прогон набора на `practice-7-bugs` и повторный ручной прогон).

### BR-003: Транзакция с отказом 61 не сохраняется у Transaction Logger

* **ID:** `BR-003`
* **Заголовок:** Транзакция с ответом `responseCode=61` не попадает в Transaction Logger: поиск по PAN возвращает `total=0`.
* **Шаги.**
    1. Поднять стенд `practice-7-bugs`.
    2. Создать карту с `dailyLimit=100000`, `initialBalance=500000` (`pan=4000004591517408`).
    3. Отправить `POST /api/transactions` на сумму 150 000, `stan=222222`, `terminalId=TBUG0002`.
    4. Убедиться, что Gateway вернул HTTP 200, `status=DECLINED`, `responseCode=61`, `declineReason=EXCEEDS_AMOUNT_LIMIT`.
    5. Подождать 2 секунды и запросить `GET /api/transactions/search?pan=4000004591517408`.
    6. Дополнительно запросить запись транзакции в БД логгера по `stan=222222`.
* **Ожидалось:** отклонённая транзакция сохраняется у логгера с `status=DECLINED` и `declineReason=EXCEEDS_AMOUNT_LIMIT` (требование полноты журнала операций, контракт `GET /api/transactions/search`).
* **Получено:** ответ `GET /api/transactions/search` — `{"total":0,"transactions":[]}`; запись `stan=222222` у логгера отсутствует; ответ авторизации при этом корректен (`61 / EXCEEDS_AMOUNT_LIMIT`).
* **Доказательства:** тела ответов Gateway и `/api/transactions/search`, пустой результат поиска по `pan=4000004591517408`; идентификаторы: `pan=4000004591517408`, `stan=222222`, время операции 2026-12-15T11:05:50Z.
* **Severity:** Major — нарушена полнота журнала: операция есть в ответе клиенту, но отсутствует в хранилище для сверки и отчётности.
* **Priority:** High — отсутствие следа в логе делает невозможными сверку и разбор операций; исправление до выпуска.
* **Связи:** требование логирования всех транзакций (включая отказы) в Transaction Logger, контракт поиска `docs/api-spec.md`, сценарий `SC-003`.
* **Воспроизводимость:** 2 раза из 2 (прогон набора и повторный ручной прогон).

### BR-004: Повторный возврат по тому же `rrn` повторно зачисляет деньги

* **ID:** `BR-004`
* **Заголовок:** Повторный `POST /api/cards/{pan}/rollback` по тому же `rrn` возвращает 200 и повторно увеличивает `availableBalance`.
* **Шаги.**
    1. Поднять стенд `practice-7-bugs`.
    2. Создать карту: `bin=400000`, `cardholderName=BUG USER THREE`, `currencyCode=643`, `dailyLimit=500000`, `monthlyLimit=5000000`, `initialBalance=100000`; `pan=4000005884424616`.
    3. Отправить `POST /api/transactions` на 30 000, `stan=333333`, `terminalId=TBUG0003`; получить `rrn=634900000005`.
    4. Зафиксировать первый возврат: `POST /api/cards/4000005884424616/rollback` с телом `{"rrn":"634900000005","pan":"4000005884424616","amount":30000}`.
    5. Повторить тот же запрос без изменений.
    6. Запросить `GET /api/cards/4000005884424616` и БД `reservation_rollbacks`.
* **Ожидалось:** первый возврат — HTTP 200, баланс 100 000, одна запись возврата; повторный возврат — HTTP 409 `RollbackAlreadySatisfiedException`, баланс остаётся 100 000, вторая запись возврата не создаётся (требование идемпотентности возврата, `docs/api-spec.md`, ТЗ Card Management).
* **Получено:** первый возврат — HTTP 200, `availableBalance=100000`; повторный возврат — **HTTP 200**, `availableBalance=130000`; `GET /api/cards/...` — `availableBalance=130000`; в БД `reservation_rollbacks` — две строки по `rrn=634900000005` с `rollback_amount=30000`.
* **Доказательства:** тела обоих ответов возврата (`availableBalance` 100000 и 130000), снимок карты (`availableBalance=130000`), две строки БД `reservation_rollbacks` по `pan=4000005884424616`, `rrn=634900000005`; время операций 2026-12-15T11:05:52Z.
* **Severity:** Critical — повторный возврат создаёт деньги на карте, которых не было; при клиринге это прямое финансовое расхождение.
* **Priority:** High — критическое свойство идемпотентности входной/возвратной операции; исправление до выпуска.
* **Связи:** требование идемпотентности возврата по `rrn` (ТЗ Card Management, `docs/api-spec.md`, эндпоинт `POST /api/cards/{pan}/rollback`), сценарий `SC-004`.
* **Воспроизводимость:** 2 раза из 2 (прогон набора на `practice-7-bugs` и повторный ручной прогон).

### BR-005: Просроченная карта отклоняется с кодом 51 вместо 54

* **ID:** `BR-005`
* **Заголовок:** Авторизация по карте в статусе `EXPIRED` возвращает `responseCode=51` (недостаточно средств) при `declineReason=CARD_EXPIRED` вместо кода `54`.
* **Шаги.**
    1. Поднять стенд `practice-7-bugs` (проверка выполнена исследовательски, вне набора из пяти сценариев — `SES-01`).
    2. Создать карту `POST /api/cards`: `bin=400000`, `cardholderName=BUG USER FOUR`, `currencyCode=643`, `dailyLimit=500000`, `monthlyLimit=5000000`, `initialBalance=100000`; `pan=4000005860005611`.
    3. Перевести карту в статус `EXPIRED`: `PATCH /api/cards/4000005860005611` с телом `{"status":"EXPIRED"}`.
    4. Отправить `POST /api/transactions`: `mti=0100`, `stan=444444`, `pan=4000005860005611`, `amount=1000`, `terminalId=TBUG0004`, остальные поля по контракту.
    5. Повторить запрос на той же карте с `stan=444445` (и на второй карте `pan=4000005436941042` — тот же результат).
    6. Проверить отсутствие побочных эффектов: резерв и `limit_usage` по PAN не созданы.
* **Ожидалось:** HTTP 200, `status=DECLINED`, `responseCode=54`, `declineReason=CARD_EXPIRED` (ISO 8583 — Expired Card; ТЗ Authorization, `DeclineOutcome.CARD_EXPIRED`).
* **Получено:** `{"mti":"0100","stan":"444444","rrn":null,"authCode":null,"responseCode":"51","status":"DECLINED","declineReason":"CARD_EXPIRED","processingTimeMs":77}`; повтор `stan=444445` — тот же `responseCode=51`; карта осталась `EXPIRED`, побочных эффектов нет (`reservations` — 0, `limit_usage` — 0).
* **Доказательства:** тела ответов Gateway по `stan=444444` и `stan=444445`, снимок карты со статусом `EXPIRED`, отсутствие строк в `reservations` и `limit_usage`; идентификаторы: `pan=4000005860005611` / `pan=4000005436941042`, `stan=444444`, `stan=444445`.
* **Severity:** Major — неверный ISO-код искажает классификацию отказа для клиента, отчётности и автоматической обработки (клиент/партнёр видит «недостаточно средств» вместо «просроченная карта»).
* **Priority:** Medium — деньги и состояние не затронуты, но контракт кода ответа нарушен; исправление плановое.
* **Связи:** ТЗ Authorization / `DeclineOutcome.CARD_EXPIRED`, `docs/api-spec.md` (код 54 — Expired Card), исследовательская проверка `SES-01` (вне пяти обязательных сценариев).
* **Воспроизводимость:** 2 раза из 2 (два последовательных запроса с `stan=444444` и `stan=444445` на просроченной карте; дополнительно воспроизведено на карте `4000005436941042`).

## 5. Изоляция и воспроизводимость

* Каждый сценарий создаёт собственную карту через `POST /api/cards`; карты из `init.sql` не используются.
* `stan`, `terminalId`, `merchantId` генерируются уникально для каждого запроса; сценарии не зависят от порядка запуска.
* Все асинхронные ожидания — через Awaitility (`await().atMost(...).pollInterval(...).until(...)`); `Thread.sleep` в коде набора отсутствует.
* Обычная сборка пройдена дважды; после возврата со сломанной сборки (`docker compose down -v` → `docker compose up -d`) набор снова зелёный.
* Проверен произвольный порядок: запуск `SC-005` (с остановкой и восстановлением RabbitMQ) перед `SC-001` также зелёный; сценарии не зависят от порядка выполнения.
* Сломанная сборка поднимается официальным overlays-файлом `docker-compose.practice-7-bugs.yml`; перед переключением выполняется сброс volume (`down -v`), так как сборка содержит миграцию БД.
