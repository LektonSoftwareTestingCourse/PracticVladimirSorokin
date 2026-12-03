# Практика 6. Интеграционные тесты

[Условие практики](https://github.com/LektonSoftwareTestingCourse/Lectures/blob/main/materials/module-06-integration-tests/practice/practice-01.md).

## 1. Граница уровней

В unit-тестах практики 4 остались проверки бизнес-веток: статуса карты, срока,
лимитов, кодов отказа и обработки ошибок зависимостей. Там репозитории и HTTP-клиенты
заменены моками. Например, в `AuthServiceImplTest` вызов `upsertLimitUsage` возвращает
заданные тестом 0 или 1. Это проверяет реакцию сервиса, но не выполнение SQL.

Здесь `LimitUsageRepositoryIT` вызывает настоящий `INSERT ... ON CONFLICT`
на PostgreSQL и читает сохранённые суммы после коммита. `CardRepositoryIT` проверяет
маппинг карты и индексы. `ProcessingChainIT` связывает реальные сервисы, БД и брокер.
В цепочке один успешный платёж; вариативность бизнес-сценариев остаётся за пределами этой практики.

### Сравнение с H2

Локально выполнены те же три проверки карт на H2 2.3.232 в режиме PostgreSQL.
Схему для сравнения создал Hibernate (`create-drop`), Flyway был отключён.

| Проверка | PostgreSQL + Flyway | H2 + Hibernate |
|---|---|---|
| Сохранить и прочитать все поля карты | Проходит | Проходит |
| Запретить две активные карты с одним PAN | Проходит | Проходит |
| Создать активную карту с PAN удалённой | Проходит | `PanCollisionException` |

Первые два результата сами по себе не обнаруживают различие схем: обычный уникальный
индекс тоже запрещает дубликаты. В схеме H2 ограничение распространяется и на `DELETED`.
В PostgreSQL миграция V5.8 оставляет уникальными только PAN неудалённых карт.

Отдельно на H2 выполнен SQL частичного индекса из V5.8:
`CREATE UNIQUE INDEX uk_cards_pan ON cards (pan) WHERE cards.status != 'DELETED';`.
Получена синтаксическая ошибка на `WHERE`, SQLState `42000`.
Поэтому прогон с Hibernate и H2 не подтверждает работоспособность миграций PostgreSQL.
[Результаты сравнения](evidence/h2-comparison.json). Временный H2-класс в репозиторий не добавлен.

## 2. Persistence-checklist

| Что проверяется | Где и как |
|---|---|
| Round-trip | `CardRepositoryIT`: после сохранения карта читается в новой транзакции; сравниваются все поля модели. |
| Уникальность | Дубликат ACTIVE PAN вызывает `PanCollisionException`; исходная карта и одна строка в БД сохраняются. |
| Частичный индекс | После DELETED создаётся ACTIVE с тем же PAN. В БД две строки, репозиторий возвращает активную. |
| Миграции | Новый контейнер PostgreSQL пуст. При старте контекста CMS применяются V5.1–V5.8. |
| Диалектный SQL | `LimitUsageRepositoryIT`: первая вставка, повторный upsert без дубля, дневной и месячный лимиты, отказ первой вставки сверх лимита. |
| Границы | При накопленных 400 и лимите 500 суммы 99/100 проходят, 101 отклоняется. После отказа сумма остаётся 400. Месячный лимит проверяется при переходе на следующий день. |
| Коммиты и rollback | Arrange, Act и Assert выполняются отдельными `TransactionTemplate`. На тестах отключена общая транзакция `@DataJpaTest`. Ошибка дубликата откатывает только неудачную вставку. |
| Следы платежа | PAN/STAN исходного запроса и RRN ответа сопоставляются с сообщением RabbitMQ и записью БД Logger; проверяются usage, резерв и остаток карты. |

В Authorization таблицу `limit_usage` создаёт Hibernate с `ddl-auto: update`.
Flyway этого сервиса управляет только `rrn_seq` (V3.1). Здесь проверяется совместимость
entity и нативного upsert с PostgreSQL, а не набор миграций таблиц Authorization.

Код тестов:

- [CardRepositoryIT](../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java) — 3 проверки.
- [LimitUsageRepositoryIT](../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java) — 10 проверок с учётом параметризации.
- [ProcessingChainIT](../../services/switch/src/test/java/com/processing/integration/ProcessingChainIT.java) — платёж и poison message.

## 3. Изоляция и асинхронность

Контейнеры объявлены как статические `@Container`: один комплект на класс.
У двух репозиторных классов собственные PostgreSQL. У цепочки — отдельные PostgreSQL,
RabbitMQ, WireMock и контейнеры CMS, Authorization и Logger; Switch запускается
через `@SpringBootTest` на случайном порту.

В цепочке сервисы используют общую тестовую БД и разные таблицы истории Flyway,
как в конфигурации приложения. Перед каждым тестом выполняется
`TRUNCATE ... RESTART IDENTITY CASCADE`. Справочник BIN не очищается.
Нативная очистка удаляет и DELETED-карты, скрытые ORM-фильтром.
Основная очередь и DLQ очищаются через purge, журнал WireMock и стабы сбрасываются.
PAN/STAN генерируются для теста; RRN платежа выдаёт Authorization, а отдельного
сообщения для Logger — тест. Общих фиксированных бизнес-ключей между тестами нет.

Асинхронные проверки используют Awaitility: максимум 5 секунд, опрос каждые 100 мс.
Для наблюдения платежа создаётся отдельная очередь с той же привязкой к exchange:
тест получает копию события и не забирает сообщение у Logger.
Ожидание запуска контейнеров отдельно ограничено 60 секундами.

В DLQ-тесте публикуется `{"stan":` с JSON content type. Проверяются исходное тело,
`x-death` с `reason=rejected` и `count=1`, пустая основная очередь и `/health` Logger.
Затем отправляется валидное сообщение и проверяется его запись в БД.
DLQ читается сразу, до TTL 60 секунд.

В текущем приложении `SimpleMessageConverter` передаёт `TransactionRequest` через
Java serialization. Поэтому сырое JSON-сообщение отвергается при преобразовании
сообщения в аргумент listener; тест не проверяет парсер Jackson.
Для тестового окружения разрешена десериализация Java-сообщений; конвертер приложения не заменяется.

## 4. Цепочка и зависимости

```mermaid
flowchart LR
    T[Тест] --> S[Switch]
    S --> A[Authorization]
    A --> C[Card Management]
    subgraph managed[Managed — настоящие PostgreSQL и RabbitMQ]
        P[(PostgreSQL)]
        R[RabbitMQ]
    end
    C --> P
    A --> P
    S --> R
    R --> L[Transaction Logger]
    L --> P
    subgraph unmanaged[Unmanaged — заглушки WireMock]
        B[BIN-lookup]
        M[Merchant Acquirer]
    end
    A --> B
    S --> M
```

У CMS создаётся карта: баланс 1000, дневной лимит 500, месячный 2000.
Платёж на 100 должен вернуть `APPROVED` и код `00`. В CMS остаётся 900 и резерв 100,
в Authorization дневной и месячный usage равны 100, в Logger появляется запись
с тем же RRN и комиссией 5 из стаба Merchant Acquirer.
WireMock проверяет обращения к обоим внешним сервисам; запрос комиссии сопоставляется по PAN и STAN.

Фактический вход Switch — `POST /api/internal/route`.
Указанный в условии `/api/internal/authorize` относится к Authorization.

## 5. Запуск и результаты

Нужны JDK 21, Maven, PowerShell и запущенный Docker Desktop с Linux-контейнерами.
Из корня репозитория:

```powershell
.\scripts\run-integration-tests.ps1
```

Скрипт дважды вызывает `mvn verify` с профилем `integration-tests`.
Профиль собирает JAR зависимых сервисов перед тестированием Switch.
[Testcontainers 1.21.4](https://github.com/testcontainers/testcontainers-java/releases/tag/1.21.4)
поддерживает Docker API 1.44, который принимает текущий runner GitHub Actions.
Failsafe выполняет классы `*IT`; обычные профили сервисов пропускают интеграционные тесты.
Лёгкая сборка Switch отдельно проверена с недоступным Docker: unit-тесты и `verify` проходят.

Логи и сводка сохраняются в `services/target/integration-results/<session>/`,
XML — в `services/<module>/target/failsafe-reports/<session>/run-1/` и `run-2/`.
Хеши входных файлов проверяются после обоих запусков.

Локальный прогон 4 декабря 2026 года: **два раза по 15 интеграционных тестов**,
в каждом 0 failures, 0 errors, 0 skipped. В обоих `verify` также прошли 94 unit-теста,
Checkstyle и проверки JaCoCo. [Сводка и хеши проверенных файлов](evidence/local-checks.json).

В [workflow](../../.github/workflows/practice-6-integration.yml) job `integration-tests`
вызывает тот же скрипт и загружает отчёты обоих прогонов в артефакт.
[Прогоны GitHub Actions](https://github.com/LektonSoftwareTestingCourse/PracticVladimirSorokin/actions/workflows/practice-6-integration.yml?query=branch%3Apractice-6).
