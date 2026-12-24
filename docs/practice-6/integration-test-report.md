# Практика 6. Интеграционные тесты

## 1. Границы уровней

Unit-тесты практики 4 сохранены: правила авторизации, состояния карты, выбор маршрута, нормализация, обработка ошибок зависимостей, limiter и circuit breaker. Они проверяют бизнес-логику без инфраструктуры. API-тесты практики 5 проверяют HTTP-контракты.

В этой практике проверяются SQL, маппинг, миграции и доставка через настоящий брокер. Например, в `AuthServiceImplTest` результат `upsertLimitUsage` задаётся Mockito: возврат `0` проверяет отказ авторизации, но не сам SQL. В `LimitUsageRepositoryIT` настоящий запрос `INSERT … ON CONFLICT … DO UPDATE … WHERE` выполняется на PostgreSQL: проверяются число изменённых строк, сохранение UUID, суммы и отсутствие дубликата. При расходе 900 и дневном лимите 1000 добавление 100 проходит, 101 возвращает `0` без изменения строки.

| Класс | Объект проверки |
|---|---|
| `CardRepositoryIT` | Настоящий адаптер `CardRepositoryPersistenceAdapter`, MapStruct и PostgreSQL |
| `LimitUsageRepositoryIT` | Spring Data JPA и нативный upsert PostgreSQL |
| `TransactionLogListenerIT` | Полный Spring-контекст Logger, RabbitMQ, DLQ и PostgreSQL |
| `TransactionFlowIT` | Switch → Authorization → Cards, публикация в RabbitMQ и запись Logger |

Цепочка проверяется изнутри: по PAN/STAN/RRN сверяются резерв, баланс, суммы лимитов, сообщение и строка журнала. Gateway, интерфейс пользователя и остальные пользовательские сценарии в эту границу не входят.

Фактические особенности проекта:

- У Switch маршрут `POST /api/internal/route`. Путь `/api/internal/authorize` из задания отсутствует.
- Адаптер Cards принимает `Card` методом `create`, а не `CardModel` методом `save`, показанными в демонстрации.
- Таблица Authorization создаётся Hibernate (`ddl-auto=update`); Flyway применяет миграцию sequence. Тест сохраняет этот путь.
- Switch публикует сериализованный Java `TransactionRequest` через стандартный `SimpleMessageConverter`, хотя в описаниях есть JSON-примеры. Корректное сообщение в тестах имеет тот же формат. Битый JSON отклоняется при преобразовании аргумента listener; это не проверка JSON-парсера. Доверие десериализации включено только в Failsafe JVM и изолированном контейнере Logger.
- Logger объявляет основную очередь с DLX-аргументами, но не объявляет сам DLX/DLQ. `DeadLetterConfig` теста добавляет производственные имена, binding и TTL 60000 мс. В цепочке топологию объявляет настоящий Switch.
- Денежные поля Cards хранят целые копейки (`NUMERIC(19)`). Пробный round-trip с дробными копейками показал округление; обязательный round-trip использует целые суммы. Схема и бизнес-код не менялись.

## 2. Сравнение с H2

Эксперимент выполнен во временной копии `common` и `card-management`, с H2 2.3.232 и `MODE=PostgreSQL`. H2-зависимость и экспериментальные тесты в репозиторий не включены.

| Проверка | PostgreSQL 16 | H2 2.3.232 |
|---|---|---|
| Штатные миграции V5.1–V5.8 | Применяются | Отказ на V5.8, строка 6: `CREATE UNIQUE INDEX … WHERE`, SQLState 42000 |
| Частичный индекс отдельно на минимальной таблице | Используется штатной миграцией | Синтаксическая ошибка 42000-232 |
| Round-trip на схеме Hibernate, Flyway выключен | Основной тест использует производственную схему | Проходит |
| Дубликат активного PAN на схеме Hibernate | Основной тест отклоняет дубликат | Отклоняется, тест проходит |
| Повторное использование удалённого PAN на схеме Hibernate | На производственной схеме разрешено; две физические записи | Тест падает с `PanCollisionException` |

Почему H2 не заменяет PostgreSQL: первые две зелёные проверки на схеме Hibernate скрывают отсутствие частичного индекса. Аннотация `unique=true` создаёт глобальную уникальность PAN, тогда как V5.8 исключает `DELETED`. Отключение Flyway ради запуска H2 меняет проверяемую схему. Проверка повторного использования PAN обнаруживает это различие; штатные миграции на H2 вообще не завершаются.

## 3. Persistence-checklist

| Приём | Где проверен |
|---|---|
| Round-trip | `CardRepositoryIT.shouldPreserveAllFieldsWhenCardIsCreated`: UUID, PAN/BIN, имя, YearMonth, статус, валюта, три денежные суммы, issuerId и Instant |
| Целостность | Активный дубликат → `PanCollisionException`; после отказа остаётся одна исходная карта |
| Частичный индекс | Удалённая карта и новая активная имеют разные UUID и общий PAN; SQL видит обе строки, репозиторий возвращает активную |
| Миграции на пустой БД | Cards V5.1–V5.8 и Logger V1/V2 применяются при старте новых контейнеров |
| Нативный SQL | Authorization: insert, update существующей строки, граница 100/101, отсутствие дубликата и сохранение UUID |
| Коммиты | Внешняя транзакция JPA-среза отключена; фазы проходят через отдельные `TransactionTemplate` |
| Проверка из другого процесса | `TransactionFlowIT` читает три схемы JDBC-соединением теста после HTTP-вызова |
| Асинхронная запись | Listener и цепочка ожидают фактическую строку PostgreSQL через Awaitility |

Отдельных проверок конкурентных конфликтов, rollback распределённой транзакции и всей логики PostgreSQL в наборе нет: это выходит за обязательные сценарии.

## 4. Изоляция и запуск

Контейнеры статические, на класс. Глобального singleton нет; Failsafe использует один fork за раз и отдельную JVM для класса. Параллельное выполнение JUnit выключено. Перед каждым тестом выполняется `TRUNCATE … RESTART IDENTITY CASCADE`; история Flyway не очищается. У JPA-срезов `NOT_SUPPORTED` отключает транзакцию тестового фреймворка; Arrange, Act и Assert не разделяют persistence context.

PAN создаётся для каждого теста, STAN генерируется заново; RRN цепочки генерирует настоящий Authorization в свежем окружении. Справочник BIN после очистки задаётся явно через API, затем через API создаётся собственная карта и переводится в `ACTIVE`. В цепочке один PostgreSQL содержит отдельные схемы `cards`, `auth`, `logger`. Контейнеры связаны отдельной Docker-сетью; внешние порты случайные. Пользовательский `.env` не используется.

Перед сценарием очереди очищаются через purge, WireMock сбрасывается и получает новые mappings. Проверочная exclusive/auto-delete очередь привязана к `smp.transactions` с `transaction.log`: она получает собственную копию, не отнимая сообщение у Logger. Poison-тест сразу забирает сообщение из DLQ, сверяет исходные байты и `x-death`, проверяет пустую основную очередь, затем сохранение корректного события.

Асинхронные утверждения: максимум 5 секунд, опрос каждые 100 мс. Готовность контейнеров и HTTP-приложений проверяется отдельно wait strategies; у Switch используется `/actuator/health`, который открывает соединение с RabbitMQ и запускает объявление топологии; `Thread.sleep` отсутствует. Приложения запускаются из предварительно собранных исполняемых JAR, копируемых в контейнеры.

Запуск из корня репозитория при доступном Docker и JDK 21:

```bash
./scripts/run-integration-tests.sh
```

Скрипт определяет Docker endpoint активного контекста. Для Colima задаёт socket override `/var/run/docker.sock`; локально Colima запущена с 4 CPU и 4 ГиБ RAM. Далее выполняет:

```bash
mvn -B -f services/pom.xml \
  -pl common,card-management,authorization,transaction-logger,switch -am package -DskipTests
mvn -B -f services/pom.xml -Pintegration-tests verify
mvn -B -f services/pom.xml -Pintegration-tests verify
```

Surefire выполняет unit-тесты; Failsafe 3.5.2 — `*IT` на `integration-test`/`verify`. Testcontainers 1.21.4, PostgreSQL `16-alpine`, RabbitMQ `3.13-management-alpine`, официальный WireMock `3.13.2`. JaCoCo подключён к Surefire: интеграционные проверки не повышают процент unit-покрытия Switch.

Workflow `.github/workflows/integration-tests.yml`, job `integration-tests`, запускается автоматически на push/PR и вручную. Два `verify` выполняются последовательно на одном runner. Скрипт проверяет присутствие всех четырёх XML, число выполненных проверок и отсутствие skipped/errors/failures. Для каждого прогона отдельно сохраняются Maven log, Failsafe XML/TXT и журналы контейнеров в `services/target/integration-tests/run-1` и `run-2`. Артефакт `integration-test-results` выгружается с `if: always()`; отсутствие файлов считается ошибкой.

## 5. Цепочка и зависимости

```mermaid
flowchart LR
    T[TransactionFlowIT] -->|HTTP /api/internal/route| S[Switch — настоящий]
    T -->|создать и активировать карту| C[Card Management — настоящий]
    S -->|HTTP| A[Authorization — настоящий]
    A -->|HTTP reserve| C
    A -->|BIN: unmanaged| W[WireMock]
    S -->|Merchant Acquirer: unmanaged| W
    C -->|managed: схема cards| P[(PostgreSQL)]
    A -->|managed: схема auth| P
    S -->|managed: publish| R[(RabbitMQ)]
    R -->|transaction-log| L[Transaction Logger — настоящий]
    L -->|managed: схема logger| P
    R -->|отдельная копия| Q[Проверочная очередь]
    T -.->|JDBC: резерв, баланс, лимиты, журнал| P
    T -.->|получить публикацию| Q
```

WireMock проверяется и по журналу запросов: реальный Authorization обращается к BIN Lookup, Switch — к Merchant Acquirer. Простой ответ `APPROVED` без следов в БД и сообщения не удовлетворяет тесту.

## Результаты проверки

Локально, JDK 21, Colima, 04.12.2026:

| Класс | Прогон 1 | Прогон 2 |
|---|---:|---:|
| `CardRepositoryIT` | 3/3 | 3/3 |
| `LimitUsageRepositoryIT` | 4/4 | 4/4 |
| `TransactionLogListenerIT` | 1/1 | 1/1 |
| `TransactionFlowIT` | 1/1 | 1/1 |
| Всего | 9/9 | 9/9 |

Оба `verify` завершились `BUILD SUCCESS`, failures/errors/skipped — 0. Длительность: 3:36 и 3:47. В каждом архиве присутствуют четыре Failsafe XML/TXT и 11 журналов контейнеров.

Чистая регрессия `mvn -f services/pom.xml -pl gateway,switch,authorization,card-management -am clean verify`: 203 unit-теста (Gateway 68, Cards 33, Switch 67, Authorization 35), без ошибок и пропусков. Checkstyle — 0 нарушений. Switch: 61/72 ветвей, 84,72%; Quality Gate ≥70% проходит. Синтаксис Bash/Python и структура YAML проверены. Публичные API и исходники `src/main` не изменены.

Локальные доказательства: `services/target/integration-tests/{run-1,run-2}`, `unit-regression.log`, `h2-experiment/`. Последние два материала относятся к локальной проверке; CI выполняет двойной интеграционный прогон. Временная H2-сборка завершилась ожидаемой ошибкой сценария повторного использования PAN; обе проверки неподдерживаемого DDL подтвердили ожидаемый отказ.

Удалённый результат Actions подтверждается после push. Для сдачи нужен Issue с меткой `practice-6` и ссылками на зелёный workflow, этот отчёт и четыре класса `*IT`.
