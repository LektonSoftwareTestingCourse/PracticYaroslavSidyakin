# API-тесты СМП — отчёт

## 1. Покрытие

Источники: `docs/api/openapi.yaml`, `docs/api-spec.md`, контроллеры, DTO, обработчики ошибок и `gateway/src/main/resources/application.yml`. Проверяются реальные сервисы в отдельном Compose-стенде. Технические отказы воспроизводятся управляемым прокси; его ответы не считаются проверкой обработчиков ошибок БД.

| Эндпоинт | Проверяемые HTTP-коды | Набор |
|---|---|---|
| `GET /health` | 200, 503 | GatewayApiTest, GatewayResilienceApiTest |
| `POST /api/transactions` | 200, 400, 429 | GatewayApiTest, AuthorizationApiTest, GatewayResilienceApiTest |
| `POST /api/cards` | 201, 400, 404 | CardApiTest |
| `GET /api/cards` | 200, 400, 413 | CardApiTest, CardQueryCombinationApiTest |
| `GET /api/cards/{pan}` | 200, 400, 404; 503 при отказе зависимости и открытом circuit breaker | CardApiTest, GatewayResilienceApiTest |
| `PATCH /api/cards/{pan}` | 200, 400, 404; некорректный JSON фактически даёт 500 | CardApiTest |
| `DELETE /api/cards/{pan}` | 204, 400, 404 | CardApiTest |
| `POST /api/cards/{pan}/reserve` | 200, 400, 402, 404, 409; отсутствие amount фактически даёт 500 | CardApiTest |
| `POST /api/cards/{pan}/rollback` | 200, 400, 404, 409 | CardApiTest |
| `POST /api/cards/generate` | 201, 400, 404 | CardApiTest |
| `POST /api/cards/bulk-update` | 200, 400 | CardApiTest |
| `GET /api/transactions/search` | 200, 400 | LoggerApiTest, QueryCombinationApiTest |
| `GET /api/transactions/export` | 200, 400 | LoggerApiTest |
| `GET /api/dashboard/stats` | 200 | LoggerApiTest |
| `GET /api/dashboard/recent` | 200, 400; текстовый limit фактически даёт 500 | LoggerApiTest |
| `GET /api/dashboard/charts` | 200, 400 | LoggerApiTest |
| `POST /api/simulator/terminal/run` | 200, 400, 422, 502, 503 | SimulatorApiTest, SimulatorFailureApiTest |
| `POST /api/simulator/terminal/start-continuous` | 200, 400, 422, 502, 503 | SimulatorApiTest, SimulatorFailureApiTest |
| `POST /api/simulator/terminal/stop` | 200, пустое тело | SimulatorApiTest |
| `POST /api/simulator/merchant/run` | 200, 400, 404, 502 | SimulatorApiTest, SimulatorFailureApiTest |
| `POST /api/simulator/merchant/fee` | 200, 400, 404 | SimulatorApiTest |
| `GET /api/simulator/merchants` | напрямую 200, через Gateway фактически 404 | SimulatorApiTest, диагностика |
| `POST /api/internal/route` | 200, 400 | RoutingApiTest, ZFaultApiTest |
| `POST /api/internal/authorize` | 200, 400, 403, 404, 422, 503 | AuthorizationApiTest, ZFaultApiTest |
| `POST /api/internal/rollback` | 200, 400, 404, 409, 503 | AuthorizationApiTest, ZFaultApiTest |
| `POST /api/internal/log` | 201, 200, 400, 409 | LoggerApiTest |
| `GET /api/bin/{bin}` | 200, 400, 404, 500 | RoutingApiTest |
| `GET /api/bins`, `GET /api/bins/{bin}` напрямую | 200; 200/404 | CardApiTest, подготовка собственных BIN |
| `POST /api/bins`, `DELETE /api/bins/{bin}` напрямую | 201/400/409; 204/404 | CardApiTest |
| `GET /v3/api-docs`, `/switch-docs`, `/logger-docs`, `/terminal-docs`, `/merchant-docs`, `/cards-docs` через Gateway | 200, документ OpenAPI | DocumentationApiTest |
| Декларированные `POST /api/simulator/terminal/start`, `GET .../status` | ожидаются 202/200, фактически 500/500 | SimulatorApiTest, диагностика |

BIN Mapping не опубликован через Gateway; его прямой API используется для изолированных наборов карт. Проверки Card CRUD, reserve и rollback включают обращения через Gateway и прямую проверку состояния в Card Management.

Числа ниже — JUnit-инвокации, включая параметризацию. Вспомогательные HTTP-запросы не считаются отдельными тестами.

| Класс | Основной набор |
|---|---:|
| AuthorizationApiTest | 80 |
| CardApiTest | 124 |
| CardQueryCombinationApiTest | 8 |
| DocumentationApiTest | 6 |
| GatewayApiTest | 49 |
| GatewayResilienceApiTest | 3 |
| LoggerApiTest | 121 |
| QueryCombinationApiTest | 16 |
| RoutingApiTest | 16 |
| SimulatorApiTest | 28 |
| SimulatorFailureApiTest | 8 |
| ZFaultApiTest | 22 |
| **Всего** | **481** |

Три последовательных прогона выполнены на одном стенде с сохранением данных между прогонами. Checkstyle: 0 нарушений.

| Прогон | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| 1 | 481 | 0 | 0 | 0 |
| 2 | 481 | 0 | 0 | 0 |
| 3 | 481 | 0 | 0 | 0 |

Отдельная диагностика: 35 проверок, 35 assertion failures, 0 errors, 0 skipped. Она воспроизводит расхождения объекта с выбранными ожиданиями и не объявляется успешным контрактным набором. Гипотеза о начальном балансе не используется как автоматическое контрактное ожидание.

## 2. Бизнес-отказы

| Исход | Код | Причина | Путь достижения и подготовка | Результат |
|---|---|---|---|---|
| Карта отсутствует | 14 | CARD_NOT_FOUND | Несуществующий PAN; удалённая карта; неизвестный BIN через Switch; HTTP 400/404 зависимости | Проверено |
| Карта неактивна | 05 | CARD_INACTIVE | Собственная карта INACTIVE, прямой Authorization и Gateway | Проверено |
| Карта заблокирована | 05 | CARD_BLOCKED | Статус BLOCKED; отдельно HTTP 402 от зависимости | Проверено |
| Срок истёк | 54 | CARD_EXPIRED | Статус EXPIRED; отдельно ACTIVE и дата запроса после expiryDate | Проверено |
| Недостаточно средств | 51 | INSUFFICIENT_FUNDS | Сумма выше известного баланса; отдельно отказ reserve HTTP 402 | Проверено |
| Превышен лимит | 61 | EXCEEDS_AMOUNT_LIMIT | Разовая сумма; накопленный дневной расход; месячный расход в разные дни | Проверено |
| Сервис недоступен | 96 | SERVICE_UNAVAILABLE | Управляемые HTTP 500/503 на чтении, reserve и rollback | Проверено |
| Неизвестная причина | 05 | UNKNOWN_REASON | HTTP 200 зависимости с отсутствующим статусом карты | Проверено |
| Резервирование не выполнено | 96 | RESERVATION_FAILED | HTTP 409 на reserve | Проверено |
| Резерв не найден | 14 | TRANSACTION_NOT_FOUND | Неизвестный RRN; HTTP 400/404 на rollback | Проверено |
| Повторный возврат | 05 | ALREADY_ROLLED_BACK | Реальный повтор rollback; отдельно HTTP 409 зависимости | Проверено |
| Ошибка возврата | 96 | ROLLBACK_FAILED | Неожиданный HTTP 418 зависимости | Проверено |
| Ошибка обновления лимита в БД | 96 | DB_UNAVAILABLE | Требуется отказ SQL-операции после успешного получения карты | Не воспроизводится обычными HTTP-данными; ограничение области |

Внутренний HTTP-код проверяется отдельно от ISO-кода. Через Gateway бизнес-отказ проверяется как HTTP 200 с точной парой responseCode/declineReason. Для технического отказа Switch проверяется его собственный ответ 05 с причиной недоступности Authorization, для неудачной публикации — 96/System error.

## 3. Валидация

Каждый запрос нарушает одно правило. Остальное тело валидно и создаётся заново.

| Поля/правило | Классы и границы | Проверки |
|---|---|---|
| Обязательные строки Gateway/Authorization/Logger | null, пустая/пробельная строка, валидное значение | Отдельные параметризованные наборы DTO каждого контракта |
| PAN, BIN, STAN, RRN, processingCode, currencyCode, MCC | Допустимая длина; длина −1/+1; недопустимые символы | GatewayApiTest, AuthorizationApiTest, CardApiTest, LoggerApiTest |
| terminalId, merchantId, issuerId, terminalType и ограниченные строки Logger | Допустимый размер; превышение; обязательность; неизвестное enum-значение | DTO-наборы и диагностика отсутствующих ограничений |
| amount, баланс, лимиты | −1, 0, положительное; ниже/равно/выше баланса и лимита; дробная сумма | Основной набор; отсутствующие ограничения — диагностика |
| Срок карты | Последний день месяца до 23:59:59 UTC; первый день следующего месяца | AuthorizationApiTest |
| create/patch/reserve/rollback/generate/bulk | Форматы полей, отрицательные лимиты, нулевая сумма, RRN, допустимые статусы и выборки | CardApiTest |
| Генерация | count=0/−1, допустимый малый count, превышение максимума | CardApiTest; массовая генерация 10000 карт исключена как объёмный сценарий |
| Поиск Logger | limit=1/500 и 0/−1/501; offset=0/1 и −1/за выборкой | LoggerApiTest |
| Список Cards | limit=1/10000 и 0/−1/10001; offset=0/−1/за выборкой | CardApiTest |
| Даты и фильтры | Нижняя/верхняя дата, полный UTC-день, обратный диапазон, отсутствие совпадений, отрицательные значения фильтров | CardApiTest, LoggerApiTest |
| Terminal и Merchant | count/tps: 0, −1, валидное; отсутствующий/неизвестный сценарий; ключи запроса комиссии | SimulatorApiTest |
| JSON и типы | Неразбираемый JSON, null-тело, неверный UUID/enum/дата | GatewayApiTest, RoutingApiTest, LoggerApiTest, диагностика Cards/Terminal |

Для ошибок проверяются тело, принадлежность сервису и сообщение правила. Когда приложение не возвращает имя поля, это подтверждено отдельной диагностикой, а не заменено проверкой произвольного 4xx.

## 4. Расхождения контракта и реализации

Наблюдаемое поведение подтверждено HTTP-запусками. Основные источники ожиданий — публичный контракт и требования практики; при противоречии источников выбор указан отдельно. Код приложения не изменялся.

| Декларировано | Наблюдается | Источник | Классификация |
|---|---|---|---|
| MTI ответа 0110 | Успешный Authorization и Gateway возвращают 0100 | OpenAPI AuthorizationResponse | Дефект контракта ответа |
| Числовые форматы mti/STAN/PAN/processingCode/валюты/MCC, допустимый terminalType | Прямой Authorization проверяет преимущественно длину; часть неверных значений одобряется, буквенный PAN превращается в 404 | OpenAPI AuthorizationRequest | Дефект валидации |
| Положительная целая сумма | Прямой Authorization: 0 → 404 CARD_NOT_FOUND; 0.5 → 200 APPROVED | OpenAPI amount | Дефект валидации и причины отказа |
| Валюта из цифр | Gateway принимает ABC и 6A3 | OpenAPI currencyCode | Дефект валидации |
| Приоритет проверки лимита перед балансом | При одновременном превышении возвращается 51 вместо 61 | tz/04, алгоритм | Дефект порядка бизнес-проверок |
| Rollback освобождает использованный лимит | Баланс возвращён, повторная сумма отклоняется по лимиту | tz/04, reversal | Дефект состояния лимита |
| Ошибка валидации сообщает поле и правило | Authorization не возвращает сообщение о stan; Cards сообщает только Value can not be negative; Terminal и Merchant указывают тип enum без имени поля | Требования практики 5 | Дефект диагностического контракта |
| Гипотеза практики 2: начальный баланс неотрицательный | Cards создаёт карту с initialBalance=−1, HTTP 201 | Старый кейс D-09; в tz/05 и OpenAPI явного minimum нет | Открытый вопрос к контракту, не доказанный дефект. Наблюдение не считается проваленным контрактным тестом |
| amount резервирования обязателен | Без amount возвращается 500 | OpenAPI ReserveRequest.required | Дефект валидации/обработки ошибки |
| Некорректный JSON/enum — ошибка клиента | Cards PATCH возвращает 500 | tz/05, HTTP-контракт | Дефект обработки ошибки |
| Возврат не превышает резерв | После reserve=10 rollback=11 принимается, HTTP 200 | Контракт reversal | Дефект денежного состояния |
| issuerId содержит 6–10 заглавных букв/цифр | Создание BIN принимает short, LOW и bad-id | CreateBinIssuerRequest/IssuerId | Дефект ограничения |
| Удалённая карта недоступна через Gateway | GET → DELETE 204 → GET возвращает старый 200 из кэша | DELETE-контракт Cards | Дефект инвалидации кэша |
| Форматы PAN/MCC применяются к фильтрам | Logger принимает pan=12345 и mcc=ABCD, HTTP 200 | Статический OpenAPI | Дефект/расхождение валидации фильтров |
| recent.limit ≤ 100 | recent принимает 500 и отклоняет 501 | Статический OpenAPI против DashboardController | Расхождение версии контракта. Основной набор проверяет реализованную границу 500; выбор основан на ограничении контроллера |
| Неверный тип целочисленного limit — ошибка клиента | recent?limit=abc возвращает 500; search/export возвращают 400 с указанием limit | OpenAPI limit.type=integer; обработчики Logger | Дефект обработки неверного типа параметра |
| Ошибка диапазона сообщает нарушенные поля | charts с from>to возвращает 400 с пустым message | Требования практики 5; ChartRangeValidator | Дефект сообщения об ошибке |
| Повтор internal/log возвращает LogResponse со status=already_exists | HTTP 200 содержит сохранённую TransactionResponse со status=APPROVED/DECLINED | Статический OpenAPI против InternalTransactionController | Расхождение версии ответа. Основной набор проверяет сохранённую транзакцию по действующему контроллеру, включая неизменность данных |
| Card.expiryDate имеет формат MMYY | Создание и чтение карты возвращают YYYY-MM | Статический OpenAPI против CardModel/YearMonth | Расхождение версии формата. Основной набор использует формат действующего DTO; формат запроса Authorization проверяется отдельно |
| Справочник merchants доступен через Gateway | Прямой запрос 200, Gateway 404 | OpenAPI и MerchantController против маршрутов Gateway | Дефект маршрутизации |
| Terminal start → 202 с runId, status → 200 | Оба пути дают 500; реализованы start-continuous и stop с другим контрактом | OpenAPI против TerminalSimulatorController | Расхождение версии контракта |

## 5. Обоснование достаточности

Набор построен по операциям, DTO-ограничениям, обработчикам ошибок и бизнес-исходам. Проверяются успешный ответ, границы и отрицательные классы; одинаковые правила объединены параметризацией.

- L16 в QueryCombinationApiTest покрывает все 36 пар девяти параметров: status, issuerId, mcc, merchantId, declineReason, dateFrom, dateTo, limit, offset. Для каждой пары присутствуют четыре сочетания наличия/отсутствия. PAN фиксирует собственную выборку; значения и границы проверяются отдельно. Ожидаемые total, состав и порядок заданы таблицей.
- L8 в CardQueryCombinationApiTest покрывает все 15 пар шести параметров: status, issuerId, startDate, endDate, limit, offset. Каждое из четырёх сочетаний присутствует дважды. Собственный BIN изолирует восемь карт; состав, total и размер страницы заданы таблицей. Cards не гарантирует сортировку: без пагинации проверяется точный набор PAN, со страницами — размер, принадлежность выборке и отсутствие дубликатов. Порядок строк не заявляется.
- Logger проверяется для новой записи, точного повтора, эквивалентных чисел с разным scale, изменения createdAt и конфликтов бизнес-полей. При конфликте проверяется неизменность исходной записи. Поиск использует реальный PAN-фильтр и GPath по идентификатору.
- Сквозной сценарий проверяет Gateway → Switch → Authorization → сохранение → поиск, включая PAN, STAN, RRN, authCode, сумму, статус и issuerId.
- При отказе публикации проверяются 96/System error, восстановленный баланс и устойчивое отсутствие своей записи после восстановления соединения. Awaitility during=3 с, atMost=8 с, pollInterval=250 мс. Наличие ожидается до 15 с с опросом 250 мс.
- Проверены JSON Schema ответа Logger 201, заголовки Content-Type, X-Request-Id, X-Cache, Content-Disposition и Retry-After.
- Проверки rate limiter и circuit breaker используют дополнительный Gateway: capacity=1, refill=0.2/с, открытие после трёх отказов на 1 с. Код приложения тот же; изменена тестовая конфигурация.

Осознанные ограничения:

- Отказ SQL/upsert, конфликт транзакций БД, Logger DataAccessException→503 и отказы commit не подменяются HTTP-ответом прокси. Они требуют управления БД и относятся к модулю 6. Для этих обработчиков полное покрытие HTTP-кодов не заявляется.
- WebSocket, непосредственная проверка RabbitMQ/DLQ/outbox и JDBC не входят в синхронный HTTP-набор. Ошибка публикации наблюдается через ответ и HTTP-состояние, без чтения очереди или БД.
- Аутентификация доступа отсутствует в СМП; фиктивные проверки токенов не добавлялись. Swagger UI, все динамические метрики Actuator, dashboard frontend и нагрузочная генерация не являются бизнес-контрактами этого набора.
- Симуляторы выбирают карту сами и не принимают PAN в запросе. Их проверки утверждают результат конкретного запуска; финансовые эффекты на собственной карте доказываются отдельным Gateway-сценарием.
- 35 проверок расхождений сохраняются в диагностическом наборе с исходными ожиданиями. Они не объявлены успешными и не устранены изменением приложения. Основной набор и диагностика запускаются отдельно и имеют отдельные XML-результаты.

## 6. Доказательства работоспособности проверок

Мутации применены к отдельным временным копиям исходников. Основные исходники и JAR не перезаписывались. Красный результат принимается только при выполненном тесте с assertion failure, без ошибок выполнения; затем проверяется зелёный результат того же теста на восстановленном сервисе.

| Тест | Внесённое изменение | Красный результат | После восстановления |
|---|---|---|---|
| AuthorizationApiTest.shouldApproveValidAuthorization | authCode укорочен до пяти символов | 1 failure, 0 errors | 1 pass |
| GatewayApiTest.shouldMakeApprovedTransactionSearchableWhenSubmittedThroughGateway | Код одобрения 00 заменён на 99 | 1 failure, 0 errors | 1 pass |
| LoggerApiTest.shouldReturnExistingTransactionWhenIdenticalMessageIsDeliveredAgain | Отключены предварительная дедупликация и обработка конфликта | Повтор возвращает 201 вместо 200; 1 failure, 0 errors | 1 pass |

Доказательства: `services/api-tests/target/proofs/summary.json`, подкаталоги red/green с Surefire XML и журналами сборки/сервисов. Скрипт `scripts/prove-api-tests.py` восстанавливает сервис и при неуспешном эксперименте.

## 7. Порядок запуска

Требуются JDK 21, Maven, Python 3.10+, работающий Docker с Compose. Команды выполняются из корня репозитория.

```bash
# Основной набор, три последовательных прогона.
bash scripts/run-api-tests.sh

# Полная проверка, как в CI: три мутации, диагностика, три основных прогона.
bash scripts/run-api-tests.sh --proofs --diagnostics
```

Скрипт собирает приложения, создаёт отдельный стек smp-api-tests с портами 18080–18096 и 19000, дожидается HTTP-готовности, выполняет проверки, сохраняет журналы и удаляет свой стек вместе с тестовым томом. Основной Compose и пользовательский `.env` не используются. Между тремя основными прогонами данные сохраняются.

Для точечного запуска и исследования:

```bash
bash scripts/run-api-tests.sh --runs 1 --keep
mvn -f services/pom.xml -Papi-tests -Dtest=LoggerApiTest verify
mvn -f services/pom.xml -Papi-tests -Dgroups=defect -Dapi.excludedGroups= test
docker compose --env-file /dev/null -f services/api-tests/compose.yaml -p smp-api-tests down -v
```

В macOS оболочка выбирает установленный JDK 21. При прямом запуске Maven JAVA_HOME также должен указывать на JDK 21.

Автоматический workflow `.github/workflows/api-tests.yml` запускается на push/pull request при изменениях сервисов, скриптов или самого workflow; доступен и workflow_dispatch. Артефакт `api-test-results` содержит run-1/run-2/run-3, диагностику, доказательства мутаций и Compose-журналы. Его скачивают из Actions → API tests → нужный запуск → Artifacts. Фактический GitHub Actions проверяется после отправки ветки.

Для сдачи: ветка practice-5-sidyakin; Issue с label practice-5, ссылкой на репозиторий и CI, полным текстом этого отчёта.
