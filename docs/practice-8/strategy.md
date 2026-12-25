# Финальная тестовая стратегия СМП

## 1. Контекст и цель тестирования

Проверяется обработка покупки: Gateway → Switch → Authorization → Cards, затем публикация в RabbitMQ, сохранение в Logger и отправка уведомлений. Цель — проверить решение по операции, изменения баланса и лимитов, доставку сообщений. Автотесты выполняются локально и в GitHub Actions, нагрузочный прогон — на локальном стенде. Данные тестовые.

[В практике 2](../practice-2/test-strategy.md) планировалось тестирование Authorization и Cards. За семестр unit-тесты добавлены также для Gateway и Switch, API-тесты охватили HTTP-интерфейсы проекта. Интеграционные тесты работают с PostgreSQL и RabbitMQ, E2E проверяют ответ, состояние БД и асинхронный след.

Из первоначального плана остались непроверенными конкурентные денежные операции, сбой commit и восстановление брокера. Нагрузочный smoke проверяет штатный поток и не заменяет тест на гонку по одной карте. Дефекты учебной сборки `practice-7-bugs` рассматриваются отдельно от основной сборки.

## 2. Карта покрытия

В ячейках указаны тесты и отчёты по соответствующим правилам. «—» означает отсутствие проверки на этом уровне.

| Требование / сервис | Unit | API | Интеграционные | E2E | Нагрузка |
|---|---|---|---|---|---|
| Gateway: валидация, limiter, circuit breaker | [валидация](../../services/gateway/src/test/java/com/processing/gateway/validation/TransactionRequestValidatorTest.java), [limiter](../../services/gateway/src/test/java/com/processing/gateway/ratelimit/InMemoryRateLimiterTest.java), [breaker](../../services/gateway/src/test/java/com/processing/gateway/circuitbreaker/InMemoryCircuitBreakerTest.java) | [контракт](../../services/api-tests/src/test/java/com/processing/apitests/GatewayApiTest.java), [защита](../../services/api-tests/src/test/java/com/processing/apitests/GatewayResilienceApiTest.java) | — | [вход через Gateway, SC-001–005](../practice-7/e2e-report.md#2-сценарии) | [p95, RPS, ошибки](load-report.md) |
| Switch: маршрутизация, отказ зависимости, публикация и rollback | [маршрут](../../services/switch/src/test/java/com/processing/service/RoutingServiceTest.java), [авторизация](../../services/switch/src/test/java/com/processing/service/AuthorizationClientTest.java), [публикация](../../services/switch/src/test/java/com/processing/service/RouteServiceTest.java) | [маршрутизация](../../services/api-tests/src/test/java/com/processing/apitests/RoutingApiTest.java), [отказ публикации](../../services/api-tests/src/test/java/com/processing/apitests/ZFaultApiTest.java) | [реальный поток и публикация](../../services/switch/src/test/java/com/processing/integration/TransactionFlowIT.java) | [SC-001, SC-005](../practice-7/e2e-report.md#2-сценарии) | [успешный поток](load-report.md) |
| Authorization: статусы, срок, баланс, лимиты | [AuthServiceImplTest](../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java) | [AuthorizationApiTest](../../services/api-tests/src/test/java/com/processing/apitests/AuthorizationApiTest.java) | [реальный upsert и границы](../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java) | [SC-001–003](../practice-7/e2e-report.md#2-сценарии) | [NORMAL, лимиты с запасом](load-report.md) |
| Cards: Лун, лимиты, резерв, повторный возврат | [CardTest](../../services/card-management/src/test/java/com/processing/cardmanagement/models/CardTest.java), [сервис](../../services/card-management/src/test/java/com/processing/cardmanagement/services/CardServiceImplTest.java), [Лун](../../services/card-management/src/test/java/com/processing/cardmanagement/services/LuhnValidatorTest.java) | [CRUD и границы](../../services/api-tests/src/test/java/com/processing/apitests/CardApiTest.java), [фильтры](../../services/api-tests/src/test/java/com/processing/apitests/CardQueryCombinationApiTest.java) | [round-trip, коллизия, удалённый PAN](../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java) | [SC-001, SC-002, SC-004](../practice-7/e2e-report.md#2-сценарии) | [50 собственных активных карт](load-report.md) |
| Logger: сохранение, дедупликация, фильтры, DLQ | — | [LoggerApiTest](../../services/api-tests/src/test/java/com/processing/apitests/LoggerApiTest.java), [пары параметров](../../services/api-tests/src/test/java/com/processing/apitests/QueryCombinationApiTest.java) | [битое сообщение → DLQ → корректное в PostgreSQL](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/listener/TransactionLogListenerIT.java) | [след всех SC](../practice-7/e2e-report.md#2-сценарии) | [корреляция PAN/STAN/RRN, очереди](load-report.md) |
| BIN Lookup, Merchant Acquirer | — | [маршрутизация](../../services/api-tests/src/test/java/com/processing/apitests/RoutingApiTest.java), [симулятор](../../services/api-tests/src/test/java/com/processing/apitests/SimulatorApiTest.java) | [WireMock на внешних границах](../../services/switch/src/test/java/com/processing/integration/TransactionFlowIT.java) | [настоящие сервисы в стенде](../practice-7/e2e-report.md#изоляция-и-наблюдение) | [настоящие сервисы в стенде](load-report.md) |
| RabbitMQ / Notification | — | — | [доставка и DLQ Logger](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/listener/TransactionLogListenerIT.java) | [уведомления по PAN/RRN](../../services/e2e-tests/src/test/java/com/processing/e2e/practice7/E2eStack.java) | [Ready/Unacked](load-report.md) |
| Terminal Simulator | — | [SimulatorApiTest](../../services/api-tests/src/test/java/com/processing/apitests/SimulatorApiTest.java) | — | — | [start-continuous / stop, уникальность STAN](load-report.md) |

Подробные результаты: [API-тесты](../practice-5/api-test-report.md), [интеграционные тесты и сравнение H2/PostgreSQL](../practice-6/integration-test-report.md), [E2E и баг-репорты](../practice-7/e2e-report.md).

## 3. Карта рисков

Вероятность и влияние оценены по устройству системы и результатам тестов.

| ID | Событие и последствие | Вероятность | Влияние | Обоснование | Проверка / остаток |
|---|---|---|---|---|---|
| R1 | Отклонённая покупка уменьшает баланс или расходует лимит | Средняя | Высокое | BR-001/002 в учебной сборке показывают изменения данных при правильном ответе об отказе | [SC-002/003 и снимки БД](../practice-7/e2e-report.md); конкурентные операции не проверены |
| R2 | Повторный rollback повторно зачисляет деньги | Средняя | Высокое | BR-003 воспроизводится при повторе одного RRN | [SC-004](../practice-7/e2e-report.md), [Cards API](../../services/api-tests/src/test/java/com/processing/apitests/CardApiTest.java); одновременные повторы не проверены |
| R3 | При сбое публикации или обработки теряется запись об операции | Средняя | Высокое | Ответ клиенту и запись Logger разделены брокером; в BR-004 ответ получен, но записи нет | [публикация и rollback](../../services/switch/src/test/java/com/processing/service/RouteServiceTest.java), [DLQ](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/listener/TransactionLogListenerIT.java), [нагрузка](load-report.md); перезапуск брокера не проверен |
| R4 | Одновременные покупки превышают доступный баланс или лимит | Средняя | Высокое | Чтение состояния и изменение данных распределены между сервисами и транзакциями | [SQL upsert](../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java) проверен последовательно; гонка по одной карте не проверена |
| R5 | Ошибка BIN или недоступность Authorization приводят к неверному решению по операции | Средняя | Высокое | Решение зависит от синхронных вызовов других сервисов | [RoutingServiceTest](../../services/switch/src/test/java/com/processing/service/RoutingServiceTest.java), [SC-005](../practice-7/e2e-report.md); длительные каскадные отказы не проверены |
| R6 | Под нагрузкой растут задержки ответов и очередь сообщений | Средняя | Высокое | В предварительном прогоне исчерпался пул соединений Authorization | [smoke 5 RPS](load-report.md); предел мощности и длительная нагрузка не проверены |
| R7 | Проверки на H2 пропускают ошибку, возникающую в PostgreSQL | Высокая | Среднее | Частичный индекс и upsert зависят от диалекта SQL | [Сравнение H2/PostgreSQL](../practice-6/integration-test-report.md), производственные миграции в IT |

## 4. Сводка дефектов практики 7

Четыре дефекта найдены в сборке с внесёнными ошибками `practice-7-bugs`, каждый воспроизведён дважды. На основной сборке сценарии проходили до и после этих проверок.

| Severity | Дефект | Звенья | Последствие | Доказательство |
|---|---|---|---|---|
| Critical | BR-001: при `51` создаются резерв и расход | Данные; ответ об отказе правильный | Баланс 500 → −1, удержание 501 | [BR-001](../practice-7/e2e-report.md#br-001-покупка-при-недостатке-средств-изменяет-баланс-и-создаёт-резерв-несмотря-на-отказ-51), [первый прогон](../practice-7/evidence/bugs-1.json), [повторный прогон](../practice-7/evidence/bugs-2.json) |
| Critical | BR-003: повтор возврата принят повторно | Ответ / данные / след | 200 вместо 409, баланс 11500 вместо 10000, два события | [BR-003](../practice-7/e2e-report.md), [повторный прогон](../practice-7/evidence/bugs-2.json) |
| Major | BR-002: отказ `61` увеличивает лимиты | Данные | Расход 1001 блокирует последующие покупки | [BR-002](../practice-7/e2e-report.md) |
| Major | BR-004: отказ `61` отсутствует в Logger | Асинхронный след | Нет записи за 5 секунд при доставленных других событиях | [BR-004](../practice-7/e2e-report.md) |

Итого: 2 Critical и 2 Major, приоритет всех P1. Три падающих сценария выявили четыре дефекта. BR-001/002 обнаружены проверкой данных, BR-004 — проверкой Logger; только проверки ответа для них недостаточно.

## 5. Метрики и отчётность

### Allure

[CI Pipeline](../../.github/workflows/ci.yml) формирует четыре unit-отчёта. [E2E workflow](../../.github/workflows/e2e-tests.yml) собирает отчёт пяти сценариев с запросами, ответами и снимками БД по второму прогону основной сборки внутри job.

[Скрипт Allure](../../scripts/ci/allure-report.py) переносит историю из предыдущего запуска той же ветки. На ветке `practice-8` успешно завершены три отдельных CI Pipeline и два E2E-запуска. В последних unit-отчётах по три точки истории, в E2E — две.

| Набор | Успешные тесты | Точек истории CI | Опубликованный отчёт |
|---|---:|---:|---|
| Gateway | 68 | 3 | [Allure Gateway](https://github.com/LektonSoftwareTestingCourse/PracticYaroslavSidyakin/actions/runs/51689879491/artifacts/17810935749) |
| Switch | 67 | 3 | [Allure Switch](https://github.com/LektonSoftwareTestingCourse/PracticYaroslavSidyakin/actions/runs/51689879491/artifacts/17811170625) |
| Authorization | 35 | 3 | [Allure Authorization](https://github.com/LektonSoftwareTestingCourse/PracticYaroslavSidyakin/actions/runs/51689879491/artifacts/17810816219) |
| Cards | 33 | 3 | [Allure Cards](https://github.com/LektonSoftwareTestingCourse/PracticYaroslavSidyakin/actions/runs/51689879491/artifacts/17810591879) |
| E2E | 5 | 2 | [Allure E2E](https://github.com/LektonSoftwareTestingCourse/PracticYaroslavSidyakin/actions/runs/51689354587/artifacts/17809444642) |

В последнем CI прошли все 203 unit-теста, ошибок и пропусков нет. В [первом E2E-запуске](https://github.com/LektonSoftwareTestingCourse/PracticYaroslavSidyakin/actions/runs/51687909608) и [втором](https://github.com/LektonSoftwareTestingCourse/PracticYaroslavSidyakin/actions/runs/51689354587) пройдено по пять сценариев. Запросы, ответы и снимки БД доступны во вложениях E2E-отчёта. Артефакты Allure хранятся 30 дней.

HTML-отчёт Gateway проверен в браузере: 68 успешных тестов и история первых двух CI-запусков.

![Allure Gateway: история CI №9 и №10](img/allure-ci-history.jpg)

### Тренд branch coverage

[Скрипт покрытия](../../scripts/ci/coverage-trend.py) собрал общий показатель branch coverage каждого модуля по трём CI-прогонам ветки `practice-8`. Все три завершились успешно.

| Прогон | Gateway | Switch | Authorization | Cards |
|---|---:|---:|---:|---:|
| [CI №9](https://github.com/LektonSoftwareTestingCourse/PracticYaroslavSidyakin/actions/runs/51687909512) | 22,29% | 84,72% | 17,59% | 17,35% |
| [CI №10](https://github.com/LektonSoftwareTestingCourse/PracticYaroslavSidyakin/actions/runs/51689333635) | 22,29% | 84,72% | 17,59% | 17,35% |
| [CI №11](https://github.com/LektonSoftwareTestingCourse/PracticYaroslavSidyakin/actions/runs/51689879491) | 22,29% | 84,72% | 17,59% | 17,35% |

Исходные счётчики JaCoCo и таблица со ссылками сохранены в артефакте [coverage-trend](https://github.com/LektonSoftwareTestingCourse/PracticYaroslavSidyakin/actions/runs/51689879491/artifacts/17811305070). В нём подтверждены все три запуска: `Complete CI runs available: 3/3`.

Покрытие стабильно: между запусками код и набор тестов не менялись. В таблице учтены ветви всего модуля, выполненные unit-тестами. Контроллеры и адаптеры БД в основном проверяются на других уровнях, поэтому общие значения Gateway, Authorization и Cards низкие. Switch покрывает 61 из 72 ветвей — 84,72%; Gate ≥70% пройден во всех трёх запусках. Конкурентные операции и восстановление доставки остаются отдельными рисками R3/R4.

### Нагрузочный smoke

За **301,014 с** обработано **1497 запросов** с уникальными STAN. Ошибок — 0%, p95 наблюдателя — 86 мс, Gateway — 81 мс. Фактический поток — 4,973 RPS при заданных 5. Все записи найдены в Logger по PAN/STAN/RRN, проверка после остановки заняла 2,012 с. В снимках очередей Ready=0, суммарный Unacked≤1.

Штатный профиль пройден. В предварительном стенде с пулами по 3 соединения возникли ожидания и ошибки; в итоговом прогоне использованы штатные пулы. Профиль, границы измерения и разбор обеих попыток — в [нагрузочном отчёте](load-report.md). Нагрузка запускается локально.

## 6. Что осталось непроверенным

| Пробел | Почему | Остаточный риск |
|---|---|---|
| Конкурентные покупки и возвраты по одной карте | Smoke не задаёт управляемое пересечение транзакций | Двойное списание/пополнение, превышение лимитов |
| Сбой commit, диска или сети в момент изменения денег | IT проверяют штатное сохранение и доставку; сбои при сохранении не воспроизводились | Частично сохранённое состояние и трудное восстановление |
| Отказ и перезапуск брокера под потоком | В нагрузке используется работающий RabbitMQ; битое сообщение проверено отдельно | Потеря/повтор события после восстановления |
| Capacity, stress, soak | По заданию требуется только 5-минутный smoke | Предел пропускной способности и утечки за часы неизвестны |
| UI Dashboard и WebSocket | Основной объект — процессинг и след через API/БД | Ошибки визуализации и клиентских подписок |
| Все документированные контракты | В диагностике практики 5 выявлены 35 расхождений с ожиданиями; согласование контракта не завершено | Клиенты могут получать неожиданные статусы и данные |

## 7. Рекомендации

1. Для рисков R2/R4 добавить параллельные покупки и повторные rollback по одному PAN/RRN. Проверять итоговые баланс, лимиты и резервы в БД, чтобы выявить двойное списание или зачисление.
2. Для R3 проверить перезапуск RabbitMQ и Logger во время публикации. Сверить операции по идентификаторам и проверить дубликаты, чтобы определить поведение доставки после восстановления.
3. Согласовать DTO, OpenAPI и ожидаемые статусы по 35 расхождениям практики 5. После согласования включить диагностические проверки в основной набор и контролировать совместимость API.
4. Для R6 повторять smoke с тем же профилем и ресурсами стенда. Это позволит сравнивать задержки и throughput между версиями.
