# А3. C4 Level 3 — Component

Внутреннее устройство двух сервисов ядра. Эта диаграмма нужна, чтобы понять, что можно
проверить изолированно (unit), что требует подмены зависимости, а что — реальной базы
или очереди.

## Authorization

```mermaid
flowchart TB
    SW_IN["от Switch<br/>HTTP POST /api/internal/authorize<br/>POST /api/internal/rollback"]

    subgraph AUTHSVC["authorization"]
        CTRL["AuthControllerImpl<br/>REST-контроллер<br/>маппинг declineReason в HTTP-код"]
        HEALTH["HealthControllerImpl<br/>HealthServiceImpl<br/>GET /health"]
        SVC["AuthServiceImpl<br/>вся бизнес-логика решения<br/>@Transactional"]
        RRN["generateRRN / generateAuthCode<br/>внутри AuthServiceImpl<br/>блок из 1000 номеров"]
        CMSCL["CardManagementClientImpl<br/>HTTP-клиент<br/>маппинг кодов в исключения"]
        BINCL["BinLookupClient<br/>HTTP-клиент<br/>таймауты 3с и 5с<br/>любая ошибка в Optional.empty"]
        REPO["LimitUsageRepository<br/>JPA, нативный upsert<br/>sequence rrn_seq"]
        NOTIF["AuthorizationEventNotifierImpl<br/>17 типов событий"]
        LIST["AuthorizationLogEventListenerImpl<br/>пишет только в лог"]
        CLEAN["CleanupServiceImpl<br/>@Scheduled, 2-го числа месяца<br/>чистит limit_usage"]
    end

    CMS_OUT["card-management<br/>HTTP"]
    BIN_OUT["bin-lookup<br/>HTTP"]
    DB[("PostgreSQL<br/>limit_usage, rrn_seq")]

    SW_IN --> CTRL
    CTRL --> SVC
    SVC --> CMSCL
    SVC --> BINCL
    SVC --> REPO
    SVC --> RRN
    RRN --> REPO
    SVC --> NOTIF
    CMSCL --> NOTIF
    NOTIF --> LIST
    CMSCL -->|"GET /api/cards/PAN<br/>POST reserve, rollback"| CMS_OUT
    BINCL -->|"GET /api/bin/BIN"| BIN_OUT
    REPO -->|JDBC| DB
    CLEAN --> REPO
    HEALTH -->|"GET /health"| CMS_OUT

    classDef logic fill:#e8f5e9,stroke:#49a05a,color:#123d20
    classDef io fill:#e8f0fe,stroke:#5b8def,color:#17304f
    classDef ext fill:#fff4e5,stroke:#e08b2f,color:#53330a
    class SVC,RRN,NOTIF,LIST,CLEAN logic
    class CTRL,HEALTH,CMSCL,BINCL,REPO io
    class SW_IN,CMS_OUT,BIN_OUT,DB ext
```

### Что где лежит

| Компонент | Файл | Роль |
|---|---|---|
| `AuthControllerImpl` | [`controller/AuthControllerImpl.java`](../../../services/authorization/src/main/java/com/processing/authorization/controller/AuthControllerImpl.java) | принимает запрос, переводит `declineReason` в HTTP-код: 404, 503, 422, 403, 400 |
| `AuthServiceImpl` | [`services/AuthServiceImpl.java`](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java) | семь проверок подряд, генерация RRN и authCode |
| `DeclineOutcome` | [`constants/DeclineOutcome.java`](../../../services/authorization/src/main/java/com/processing/authorization/constants/DeclineOutcome.java) | пары «причина отказа — код ответа» |
| `CardManagementClientImpl` | [`client/CardManagementClientImpl.java`](../../../services/authorization/src/main/java/com/processing/authorization/client/CardManagementClientImpl.java) | HTTP к карточному сервису, превращает коды 400/402/404/500/503 в исключения |
| `BinLookupClient` | [`client/BinLookupClient.java`](../../../services/authorization/src/main/java/com/processing/authorization/client/BinLookupClient.java) | обогащение issuerId; при любой ошибке возвращает пустой результат |
| `LimitUsageRepository` | [`repositories/LimitUsageRepository.java`](../../../services/authorization/src/main/java/com/processing/authorization/repositories/LimitUsageRepository.java) | `INSERT ... ON CONFLICT` с проверкой лимитов, выдача блока RRN |
| `AuthorizationEventNotifierImpl` | [`events/AuthorizationEventNotifierImpl.java`](../../../services/authorization/src/main/java/com/processing/authorization/events/AuthorizationEventNotifierImpl.java) | рассылка событий внутри процесса, без брокера |
| `CleanupServiceImpl` | [`services/CleanupServiceImpl.java`](../../../services/authorization/src/main/java/com/processing/authorization/services/CleanupServiceImpl.java) | удаление записей за прошлый месяц по расписанию |

## Card Management

```mermaid
flowchart TB
    IN["от Authorization и Gateway<br/>HTTP /api/cards/**"]

    subgraph CMSSVC["card-management"]
        CC["CardController<br/>CRUD, reserve, rollback, bulk-update"]
        GC["CardGeneratorController<br/>POST /api/cards/generate"]
        BC["BinIssuerController<br/>/api/bins"]
        HC["CardManagementHealthController<br/>GET /health"]

        CS["CardServiceImpl<br/>бизнес-логика карт"]
        GS["CardGeneratorService<br/>распределение статусов<br/>95 / 3 / остаток"]
        LUHN["LuhnValidator<br/>генерация и проверка PAN"]
        TR["TransactionRunnerImpl<br/>единственная точка транзакций БД"]
        RETRY["RetryServiceImpl<br/>повтор при коллизии PAN"]

        NOTIF["CardEventNotifierImpl<br/>развилка событий"]
        OUTSAVE["OutboxEventProcessorImpl.save<br/>запись события в БД"]
        LISTEN["CardServiceLogEventListener<br/>CardMetricsEventListener"]

        OUTPROC["OutboxProcessor<br/>@Scheduled раз в 1000 мс"]
        OUTPUB["OutboxEventProcessorImpl.processSingleEvent<br/>публикация и смена статуса"]

        REPOS["CardRepository, ReservationRepository,<br/>ReservationRollbackRepository,<br/>OutboxRepository, BinIssuerRepository"]
    end

    DB[("PostgreSQL<br/>cards, reservations,<br/>reservation_rollbacks,<br/>outbox_event, bin_issuers")]
    MQ{{"RabbitMQ<br/>exchange smp.card-events"}}

    IN --> CC
    IN --> GC
    CC --> CS
    GC --> GS
    BC --> CS
    HC --> CS
    GS --> CS
    CS --> LUHN
    CS --> RETRY
    CS --> TR
    TR --> REPOS
    REPOS -->|JDBC| DB
    CS --> NOTIF
    NOTIF -->|"событие для outbox"| OUTSAVE
    NOTIF -->|"прочие события"| LISTEN
    OUTSAVE --> REPOS
    OUTPROC -->|"выбирает PENDING"| REPOS
    OUTPROC --> OUTPUB
    OUTPUB -.->|"AMQP publish<br/>ключ card.ИмяСобытия"| MQ
    OUTPUB -->|"PROCESSED или FAILED"| REPOS

    classDef logic fill:#e8f5e9,stroke:#49a05a,color:#123d20
    classDef io fill:#e8f0fe,stroke:#5b8def,color:#17304f
    classDef ext fill:#fff4e5,stroke:#e08b2f,color:#53330a
    classDef async fill:#f3e8fd,stroke:#8b5bd4,color:#2e1750
    class CS,GS,LUHN,TR,RETRY,NOTIF logic
    class CC,GC,BC,HC,REPOS io
    class OUTSAVE,OUTPROC,OUTPUB,LISTEN async
    class IN,DB,MQ ext
```

### Что где лежит

| Компонент | Файл | Роль |
|---|---|---|
| `CardController` | [`controllers/CardController.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/controllers/CardController.java) | восемь эндпоинтов: создание, чтение, список, обновление, удаление, резерв, откат, массовое обновление |
| `CardServiceImpl` | [`services/CardServiceImpl.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java) | бизнес-логика, блокировки строк на чтение для обновления |
| `Card` | [`models/Card.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/Card.java) | правила самой карты: `startReservation`, `withData`, `deleted`, `checkStatusOrThrow` |
| `LuhnValidator` | [`services/LuhnValidator.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/LuhnValidator.java) | генерация PAN с контрольной цифрой и его проверка |
| `CardGeneratorService` | [`services/CardGeneratorService.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardGeneratorService.java) | массовая генерация, распределение статусов, лимиты и балансы |
| `TransactionRunnerImpl` | [`services/TransactionRunnerImpl.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/TransactionRunnerImpl.java) | единственное место с объявлением транзакций БД |
| `CardEventNotifierImpl` | [`events/CardEventNotifierImpl.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/events/CardEventNotifierImpl.java) | развилка: событие для брокера пишется в таблицу, остальные уходят слушателям в том же процессе |
| `OutboxProcessor` | [`services/OutboxProcessor.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/OutboxProcessor.java) | планировщик, забирает события со статусом PENDING |
| `OutboxEventProcessorImpl` | [`services/OutboxEventProcessorImpl.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/OutboxEventProcessorImpl.java) | публикация в обменник и смена статуса события |
| `GlobalExceptionHandler` | [`configuration/GlobalExceptionHandler.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/configuration/GlobalExceptionHandler.java) | перевод исключений в коды: 400, 402, 404, 409, 413, 500 |

## Чего не хватало в проекте и что добавлено

Компонентного уровня в документации **нет вообще**: ни в `docs/architecture.md`, ни в
`.puml`-схеме внутренности сервисов не описаны. Есть только список эндпоинтов в
[`docs/api-spec.md`](../../../docs/api-spec.md), по которому невозможно понять, что внутри
чистая логика, а что — обращение к сети или базе.

Добавлено: обе диаграммы построены чтением пакетов
[`services/authorization/src/main/java/com/processing/authorization/`](../../../services/authorization/src/main/java/com/processing/authorization/)
и [`services/card-management/src/main/java/com/processing/cardmanagement/`](../../../services/card-management/src/main/java/com/processing/cardmanagement/);
отдельно выделен outbox как самостоятельный компонент с планировщиком, которого нет
ни на одной существующей схеме.
