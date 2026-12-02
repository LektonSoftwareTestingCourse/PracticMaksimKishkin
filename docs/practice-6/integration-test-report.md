# Отчёт по артефакту 6 — Интеграционное тестирование с Testcontainers

> **Стек тестов:** Java 21, Maven, JUnit 5, Spring Boot Test, Testcontainers (PostgreSQL 16, RabbitMQ 3.13), Awaitility,
> REST-assured
> **Запуск через CI:** job `integration-tests` в [`ci.yml`](../../.github/workflows/ci.yml) (двойной прогон
`mvn verify`), тяжёлый job `chain-tests` в [`practice-run.yml`](../../.github/workflows/practice-run.yml)

---

## 0. Что реализовано

| Задание                       | Тестовый класс                                                                                                                               | Сервис / модуль               |
|-------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------|
| 1. Персистентность карт       | [`CardRepositoryIT`](../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java)          | `services/card-management`    |
| 2. Атомарный upsert лимитов   | [`LimitUsageRepositoryIT`](../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java) | `services/authorization`      |
| 3. Сквозной проход транзакции | [`ChainTransactionIT`](../../services/chain-tests/src/test/java/com/processing/chain/ChainTransactionIT.java)                                | `services/chain-tests`        |
| 4. Poison message → DLQ       | [`TransactionLogDlqIT`](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/listener/TransactionLogDlqIT.java)  | `services/transaction-logger` |

Все классы именованы суффиксом `*IT` и исполняются плагином **maven-failsafe** на фазе `verify`. В pom-файлах
`card-management`, `authorization`, `transaction-logger` добавлена конфигурация failsafe с include `**/*IT.java`.

Команды запуска:

```bash
# Задания 1, 2, 4
mvn -f services/pom.xml -Pcard-management     -pl card-management     verify
mvn -f services/pom.xml -Pauthorization       -pl authorization       verify
mvn -f services/pom.xml -Ptransaction-logger  -pl transaction-logger  verify

# Задание 3
docker compose up -d --build
mvn -f services/pom.xml -Pchain-tests -pl chain-tests verify \
    -DskipChainTests=false -Dsmp.compose.manage=false
```

> `ChainTransactionIT` умеет поднимать и гасить стек сам (`-Dsmp.compose.manage=true`, по умолчанию);
> в CI стек поднимается отдельными шагами, поэтому тест запускается с `-Dsmp.compose.manage=false`.

---

## 1. Граница уровней: unit → интеграционные

### 1.1. Что осталось в unit-тестах (практика 4)

В практиках 4 unit-тесты проверяли **логику** с моками всех стыков:

- `CardServiceImplTest` — мок `CardRepository`, проверка бизнес-правил сервиса карт;
- `AuthServiceImplSimpleTest` — мок `LimitUsageRepository`, в т.ч. строка
  `when(limitUsageRepository.upsertLimitUsage(any(), any(), any(), any(), any())).thenReturn(1)`.

Мок `upsertLimitUsage` возвращает «как настроили». Он не проверяет ни сам SQL, ни unique-ограничение
`(pan, usage_date)`, ни атомарность `ON CONFLICT ... DO UPDATE`.

### 1.2. Что переехало в интеграционные тесты и почему

| Проверка                                                             | Уровень практики 4    | Где проверяется сейчас                        |
|----------------------------------------------------------------------|-----------------------|-----------------------------------------------|
| Логика решения `authorize` (статусы, лимиты)                         | unit, мок репозитория | остаётся в unit (`AuthServiceImplSimpleTest`) |
| Реальный SQL `upsertLimitUsage` (атомарность, граница лимита)        | **не проверялось**    | `LimitUsageRepositoryIT`                      |
| Маппинг `Card` ↔ `cards`, round-trip                                 | **не проверялось**    | `CardRepositoryIT`                            |
| Частичный уникальный индекс `uk_cards_pan WHERE status != 'DELETED'` | **не проверялось**    | `CardRepositoryIT`                            |
| Миграции V5.1–V5.8 на чистой БД                                      | **не проверялось**    | `CardRepositoryIT` (старт контекста)          |
| Сериализация через брокер, DLQ                                       | **не проверялось**    | `TransactionLogDlqIT`                         |
| Сквозной эффект цепочки в БД всех сервисов                           | **не проверялось**    | `ChainTransactionIT`                          |

**Пример (обязательный):** `upsertLimitUsage` в практике 4 подменялся моком. В `LimitUsageRepositoryIT` он
выполняется настоящим SQL `INSERT ... ON CONFLICT (pan, usage_date) DO UPDATE` на реальном PostgreSQL:
проверяются первый insert, накопление при повторном вызове без дубликата и отказ при превышении дневного лимита
(0 затронутых строк, состояние записи не меняется). Такие дефекты (опечатка в колонке, неверное условие `WHERE`,
отсутствие unique-индекса) мок не видит в принципе.

### 1.3. Почему H2 это не поймал бы

Миграция [
`V5.8__optimize_indexes_by_ignoring_unused_data.sql`](../../services/card-management/src/main/resources/db/migration/V5.8__optimize_indexes_by_ignoring_unused_data.sql)
создаёт **частичный** уникальный индекс:

```sql
CREATE UNIQUE INDEX uk_cards_pan ON cards (pan) WHERE cards.status != 'DELETED';
```

- **Частичный уникальный индекс V5.8 на H2 воспроизводится?**
    - Нет. H2 не поддерживает частичные (partial) индексы
      `CREATE ... INDEX ... WHERE ...`. Чтобы вообще поднять контекст на H2, пришлось бы отключить Flyway
      (`spring.flyway.enabled=false`) и отдать генерацию схемы Hibernate (`ddl-auto=create-drop`). При этом Hibernate
      создаст обычный уникальный индекс по `pan` (или `@Column(unique = true)`), то есть **не ту схему, что в проде**.

- **Round-trip на H2 пройдёт?**
    - Скорее всего да — базовый маппинг `VARCHAR`/`NUMERIC`/`enum` H2 поддерживает.
      И это опаснее всего: зелёный round-trip на H2 создаёт ложную уверенность, не проверяя диалект и ограничения прода.

- **Запрет дубликата активного PAN H2 поймает?**
    - Нет — в корректном сценарии. Если схему генерирует Hibernate,
      частичного индекса нет; а поведение «переиспользовать PAN удалённой карты» на обычном `UNIQUE(pan)` будет
      **отклонено ложно**. То есть H2 либо не отклоняет дубликат активной карты (если индекс не создан), либо
      отклоняет валидный PAN удалённой карты (на обычном индексе) — в обоих случаях расхождение с продом.

Аналогично для `LimitUsageRepositoryIT`: PostgreSQL-специфичные `INSERT ... ON CONFLICT ... DO UPDATE ... WHERE`,
`gen_random_uuid()` и `DATE_TRUNC('month', ...)` на H2 либо отсутствуют, либо имеют иную семантику (через `MERGE INTO`),
поэтому граница дневного лимита и атомарность на H2 не воспроизводятся. Вывод: persistence-стык проверяется
только на той же СУБД и той же мажорной версии, что в проде — `postgres:16-alpine`.

---

## 2. Persistence-checklist

| Пункт чек-листа                                 | Где покрыт                                                                            | Комментарий                                                                                                                                                                                                                         |
|-------------------------------------------------|---------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Round-trip (сохранил → прочитал → поля совпали) | `CardRepositoryIT.shouldPersistAndReadCardBackWithoutDistortion`                      | все поля `Card` проверяются после цикла Java→SQL→Java, суммы — `isEqualByComparingTo` (NUMERIC ↔ BigDecimal)                                                                                                                        |
| Ограничения целостности (unique)                | `CardRepositoryIT.shouldRejectSecondActiveCardWithSamePan`                            | вторая активная карта с тем же PAN → `PanCollisionException`                                                                                                                                                                        |
| Частичный unique + переиспользование PAN        | `CardRepositoryIT.shouldAllowReusingPanOfDeletedCard`                                 | DELETED-карта не занимает PAN в частичном индексе; новая активная карта создаётся                                                                                                                                                   |
| Миграции на чистой БД                           | `CardRepositoryIT` (`spring.flyway.enabled=true`, `ddl-auto=validate`)                | контекст стартует на пустом контейнере, накатываются V5.1–V5.8; отдельный тест проверяет `pg_indexes` для `uk_cards_pan`                                                                                                            |
| Диалектные запросы                              | `LimitUsageRepositoryIT`                                                              | `INSERT ... ON CONFLICT ... DO UPDATE`, `gen_random_uuid()`, `DATE_TRUNC` на реальном PostgreSQL                                                                                                                                    |
| Граница лимита / атомарность                    | `LimitUsageRepositoryIT.shouldRejectUpsertThatExceedsDailyLimitAndKeepStateUnchanged` | превышение дневного лимита → 0 затронутых строк, состояние не изменилось                                                                                                                                                            |
| Асинхронная доставка                            | `TransactionLogDlqIT` (валидное сообщение), `ChainTransactionIT` (след в БД Logger)   | проверка состояния через Awaitility, а не факта вызова                                                                                                                                                                              |
| Контур надёжности (DLQ)                         | `TransactionLogDlqIT`                                                                 | poison → DLQ, основная очередь пуста, сервис жив                                                                                                                                                                                    |
| Транзакционность / правило трёх транзакций      | все IT                                                                                | на тестовых методах нет `@Transactional`-обёртки; в `LimitUsageRepositoryIT` каждый upsert — в собственном `TransactionTemplate`                                                                                                    |
| Масштаб денежных колонок                        | `CardRepositoryIT`                                                                    | `cards.daily_limit/monthly_limit/available_balance` — `NUMERIC(19)` **без масштаба**, по контракту API суммы целые (копейки); в фикстуре round-trip используются целые значения, иначе PostgreSQL округлит и сравнение «покраснеет» |

---

## 3. Стратегия изоляции

**Жизненный цикл контейнеров.** Во всех Testcontainers-тестах контейнер объявлен `static @Container` —
один контейнер на класс, а не на метод. Старт `postgres:16-alpine` / `rabbitmq:3.13-management`
стоит секунды, а очистка данных — миллисекунды.

**Очистка данных — в `@BeforeEach`, не в `@AfterEach`.** Тест гарантирует чистое состояние *до себя*:

- `CardRepositoryIT` — `TRUNCATE TABLE cards RESTART IDENTITY CASCADE`;
- `LimitUsageRepositoryIT` — `TRUNCATE TABLE limit_usage RESTART IDENTITY CASCADE`;
- `TransactionLogDlqIT` — `TRUNCATE TABLE transactions` + `amqpAdmin.purgeQueue(...)` для `transaction-log` и
  `transaction-log-dlq`.

Очистка в начале не пропускается при падении теста, остановке в отладчике или убийстве процесса CI.

**Уникальные бизнес-ключи.** Каждый тест генерирует собственные значения:

- `CardRepositoryIT` — `uniquePan()` (`400000` + порядковый номер, атомарный счётчик);
- `LimitUsageRepositoryIT` — фиксированный тестовый PAN, но изолированный `TRUNCATE` до каждого теста;
- `TransactionLogDlqIT` — уникальный `id`/`stan` на сообщение;
- `ChainTransactionIT` — уникальные STAN и PAN на прогон; очистка выполняется точечно по своим ключам
  (удаление строк по `pan`/`stan`), чтобы не затрагивать данные других прогонов на общем стеке.

**Три транзакции.** На интеграционных тестах нет `@Transactional` над классом/методом, который откатывал бы весь тест.
В `CardRepositoryIT` и `LimitUsageRepositoryIT` это явно выражено
`@Transactional(propagation = Propagation.NOT_SUPPORTED)`: arrange/act/assert выполняются в разных транзакциях,
а `saveAndFlush`/`upsert` коммитятся по-настоящему, как в проде.

**Асинхронные ожидания — только Awaitility.** В `TransactionLogDlqIT` и `ChainTransactionIT` используется
`await().atMost(...).pollInterval(...).untilAsserted(...)`. `Thread.sleep` отсутствует. Для DLQ-теста сообщение
проверяется сразу (TTL очереди `transaction-log-dlq` — 60 секунд, поэтому содержимое нельзя «откладывать»).

**Особенность DLQ.** DLX `smp.transactions.dlx` и DLQ `transaction-log-dlq` объявлены конфигурацией **Switch**, а не
Transaction Logger. Поэтому в `TransactionLogDlqIT` топология мёртвых писем объявлена в тестовой конфигурации
[
`TestDlqTopologyConfig`](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/config/TestDlqTopologyConfig.java).
Это исключает потерю сообщения в DLX без привязки. Poison-сообщение отправляется с типом Java-сериализации и
битым телом: ошибка конвертации фатальна, сообщение отбраковывается при первой доставке (без ретраев) и сразу
попадает в DLQ.

**Java-десериализация и trust-all.** Switch публикует `TransactionRequest` стандартным `SimpleMessageConverter`,
то есть Java-сериализацией. Spring AMQP блокирует десериализацию классов вне allow-list и бросает
`SecurityException`. В стеке это решено переменной окружения `SPRING_AMQP_DESERIALIZATION_TRUST_ALL=true`
у контейнера `transaction-logger` в [`docker-compose.yaml`](../../docker-compose.yaml). В Maven-прогоне IT этой
переменной нет, поэтому `TransactionLogDlqIT` включает тот же режим системным свойством
`spring.amqp.deserialization.trust.all=true` в статическом блоке класса. Без этого валидное сообщение получает
`SecurityException` (не fatal) и уходит в бесконечный requeue — «сервис жив», но запись в БД не появляется.

---

## 4. Диаграмма цепочки задания 3

Сценарий `ChainTransactionIT`: `POST /api/internal/route` во **Switch** (реальная входная точка, которая
внутри вызывает `POST /api/internal/authorize` в Authorization) → Authorization → Card Management → RabbitMQ →
Transaction Logger. Проверяются следы изнутри: запись в БД Logger, изменение `limit_usage` в БД Authorization,
созданный резерв в БД Card Management.

```mermaid
flowchart LR
    C["Тест<br/>ChainTransactionIT"] -->|"POST /api/internal/route"| SW["Switch<br/>(реальный сервис)"]

    SW -->|"HTTP authorize"| AU["Authorization<br/>(реальный сервис)"]
    AU -->|"HTTP GET card / reserve"| CM["Card Management<br/>(реальный сервис)"]
    AU -->|"SQL upsertLimitUsage"| PGL[("PostgreSQL<br/>limit_usage")]

    SW -->|"publish transaction.log"| RMQ[("RabbitMQ<br/>smp.transactions")]
    RMQ -->|"queue transaction-log"| TL["Transaction Logger<br/>(реальный сервис)"]
    TL -->|"SQL INSERT"| PGT[("PostgreSQL<br/>transactions")]

    CM -->|"SQL INSERT reserve"| PGC[("PostgreSQL<br/>cards / reservations")]

    SW -.->|"HTTP fee (unmanaged-зависимость)"| MA["Merchant Acquirer<br/>симулятор СМП"]
    AU -.->|"HTTP BIN lookup (unmanaged-зависимость)"| BIN["BIN-lookup<br/>симулятор СМП"]

    classDef managed fill:#d5e8d4,stroke:#82b366;
    classDef unmanaged fill:#ffe6cc,stroke:#d79b00;
    class SW,AU,CM,TL,RMQ,PGL,PGT,PGC managed;
    class MA,BIN unmanaged;
```

Пометка зависимостей:

- **Managed (подняты как есть):** PostgreSQL, RabbitMQ и сами сервисы Switch, Authorization, Card Management,
  Transaction Logger. Их состояние целиком в нашей власти, поэтому в тестах они запускаются по-настоящему.
- **Unmanaged (внешние контракты):** BIN-lookup и Merchant Acquirer — по критерию «можно ли привести состояние
  зависимости в нужное, не спрашивая никого». В изолированном учебном стенде они реализованы внутренними
  симуляторами СМП и поднимаются в контейнерах; в реальной системе их место занимает виртуализация
  (WireMock по записанному OpenAPI-контракту), а не мок Java-клиента.

> **Отклонение от текста практики:** в задании указан `POST /api/internal/authorize` в Switch. В коде СМП
> Switch предоставляет `POST /api/internal/route` (оркестратор), а `/api/internal/authorize` — это эндпоинт
> Authorization. Чтобы проверить именно всю цепочку (включая Switch), тест вызывает `/api/internal/route`;
> вызов Authorization происходит внутри цепочки.

---
