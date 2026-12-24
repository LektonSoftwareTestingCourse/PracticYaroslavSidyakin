# А2. C4 Level 2 — Container

Внутренности СМП: контейнеры стенда и связи между ними. Главное на этой диаграмме —
**различие синхронных и асинхронных связей**, потому что они проверяются разными
типами тестов.

## Обозначения

- **Сплошная линия** — синхронный вызов: HTTP между сервисами или JDBC к базе. Вызывающий
  ждёт ответа. Проверяется API-тестом: запрос → ответ → статус-код.
- **Пунктир** — асинхронная публикация в RabbitMQ. Отправитель не ждёт потребителя.
  Проверяется интеграционным тестом: сообщение ушло → подписчик получил → состояние
  изменилось.

## Диаграмма

```mermaid
flowchart TB
    POS["POS-терминал / мерчант<br/>внешние акторы"]
    BROWSER["Браузер оператора"]

    subgraph SMP["СМП"]
        DASH["dashboard<br/>nginx + React SPA<br/>3000:3000"]
        GW["gateway<br/>Spring Cloud Gateway<br/>8080:8080"]
        SW["switch<br/>маршрутизация по BIN<br/>8082:8080"]
        AUTH["authorization<br/>решение по транзакции<br/>8083:8080"]
        CMS["card-management<br/>карты, резервирование<br/>8081:8080"]
        BIN["bin-lookup<br/>справочник BIN, in-memory<br/>8096:8080"]
        LOG["transaction-logger<br/>журнал + WebSocket<br/>8088:8080"]
        NOTE["notification-service<br/>карточные уведомления<br/>8097:8080"]
        TERM["terminal-simulator<br/>генератор транзакций<br/>8085:8080"]
        MERCH["merchant-acquirer<br/>мерчанты и комиссия<br/>8084:8080"]
        PG[("postgres<br/>PostgreSQL 16<br/>5432:5432")]
        MQ{{"rabbitmq<br/>RabbitMQ 3.13<br/>5672, 15672"}}
    end

    POS -->|"HTTP POST /api/transactions"| GW
    BROWSER -->|"HTTP"| DASH
    DASH -->|"HTTP /api/** проксирование"| GW
    BROWSER -.->|"WebSocket /ws/transactions<br/>в обход Gateway"| LOG

    GW -->|"HTTP POST /api/internal/route"| SW
    GW -->|"HTTP /api/transactions/**, /api/dashboard/**"| LOG
    GW -->|"HTTP /api/cards/**"| CMS
    GW -->|"HTTP /api/simulator/terminal/**"| TERM
    GW -->|"HTTP /api/simulator/merchant/**"| MERCH
    GW -->|"HTTP GET /health — опрос 4 сервисов"| AUTH

    SW -->|"HTTP POST /api/internal/authorize<br/>и /api/internal/rollback"| AUTH
    SW -->|"HTTP POST /api/simulator/merchant/fee"| MERCH
    SW -.->|"AMQP publish<br/>exchange smp.transactions"| MQ

    AUTH -->|"HTTP GET /api/cards/PAN<br/>POST reserve, rollback"| CMS
    AUTH -->|"HTTP GET /api/bin/BIN"| BIN

    TERM -->|"HTTP POST /api/transactions"| GW
    TERM -->|"HTTP GET /api/cards — напрямую,<br/>минуя Gateway"| CMS
    MERCH -->|"HTTP POST /api/transactions<br/>GET /api/cards"| GW

    MQ -.->|"AMQP consume<br/>очередь transaction-log"| LOG
    CMS -.->|"AMQP publish из outbox<br/>exchange smp.card-events"| MQ
    MQ -.->|"AMQP consume<br/>очередь card-notifications"| NOTE

    CMS -->|JDBC| PG
    AUTH -->|JDBC| PG
    LOG -->|JDBC| PG
    NOTE -->|JDBC| PG
    MERCH -->|JDBC| PG

    classDef svc fill:#e8f5e9,stroke:#49a05a,color:#123d20
    classDef edge fill:#e8f0fe,stroke:#5b8def,color:#17304f
    classDef infra fill:#f3e8fd,stroke:#8b5bd4,color:#2e1750
    classDef ext fill:#fff4e5,stroke:#e08b2f,color:#53330a
    class SW,AUTH,CMS,BIN,LOG,NOTE,TERM,MERCH svc
    class GW,DASH edge
    class PG,MQ infra
    class POS,BROWSER ext
```

Профиль `observability` (`prometheus`, `grafana`, `loki`, `promtail`, `autoscaler`) на
схеме не показан: он выключен по умолчанию и к пути транзакции отношения не имеет.

## Контейнеры

| Контейнер | Порт host:container | Зависит от | PostgreSQL | RabbitMQ |
|---|---|---|:---:|:---:|
| `gateway` | 8080:8080 | switch, card-management, transaction-logger | нет | нет |
| `switch` | 8082:8080 | authorization, transaction-logger, rabbitmq | нет | **да** |
| `authorization` | 8083:8080 | postgres, card-management | **да** | нет |
| `card-management` | 8081:8080 | postgres, rabbitmq | **да** | **да** |
| `transaction-logger` | 8088:8080 | postgres, rabbitmq | **да** | **да** |
| `notification-service` | 8097:8080 | rabbitmq, postgres | **да** | **да** |
| `bin-lookup` | 8096:8080 | — | нет | нет |
| `terminal-simulator` | 8085:8080 | gateway, card-management | нет | нет |
| `merchant-acquirer` | 8084:8080 | gateway | **да** | нет |
| `dashboard` | 3000:3000 | gateway, transaction-logger | нет | нет |
| `postgres` | 5432:5432 | — | — | — |
| `rabbitmq` | 5672, 15672 | — | — | — |

Источник: [`docker-compose.yaml`](../../../docker-compose.yaml), порты из
[`.env.example`](../../../.env.example). Внутри сети все Java-сервисы слушают 8080 —
различаются только порты, проброшенные на хост.

## Синхронные связи

| Источник | Класс и файл | Приёмник и эндпоинт |
|---|---|---|
| gateway | [`application.yml`](../../../services/gateway/src/main/resources/application.yml), маршрут `switch` | switch `POST /api/internal/route` |
| gateway | тот же файл, маршруты `logger`, `dashboard`, `cards`, `terminal`, `merchant` | logger, card-management, симуляторы |
| gateway | [`HealthClient.java`](../../../services/gateway/src/main/java/com/processing/gateway/health/HealthClient.java) | `GET /health` у switch, authorization, card-management, logger |
| switch | [`AuthorizationClient.java`](../../../services/switch/src/main/java/com/processing/service/AuthorizationClient.java) | authorization `POST /api/internal/authorize`, `POST /api/internal/rollback` |
| switch | [`MerchantAcquirerClient.java`](../../../services/switch/src/main/java/com/processing/service/MerchantAcquirerClient.java) | merchant-acquirer `POST /api/simulator/merchant/fee` |
| authorization | [`CardManagementClientImpl.java`](../../../services/authorization/src/main/java/com/processing/authorization/client/CardManagementClientImpl.java) | card-management `GET /api/cards/{pan}`, `POST /{pan}/reserve`, `POST /{pan}/rollback` |
| authorization | [`BinLookupClient.java`](../../../services/authorization/src/main/java/com/processing/authorization/client/BinLookupClient.java) | bin-lookup `GET /api/bin/{bin}` |
| terminal-simulator | [`GatewayClient.java`](../../../services/terminal-simulator/src/main/java/com/processing/terminalsimulator/client/GatewayClient.java) | gateway `POST /api/transactions`, **card-management `GET /api/cards` напрямую** |
| merchant-acquirer | [`GatewayClient.java`](../../../services/merchant-acquirer/src/main/java/com/processing/merchantacquirer/client/GatewayClient.java) | gateway `POST /api/transactions`, `GET /api/cards` |
| dashboard | [`nginx.conf`](../../../services/dashboard/nginx.conf) | gateway `/api/`, logger `/ws/` |

## Асинхронные связи

| Публикует | Класс и файл | Обменник и ключ | Получает |
|---|---|---|---|
| switch | [`LoggerClient.java`](../../../services/switch/src/main/java/com/processing/service/LoggerClient.java) | `smp.transactions`, ключ `transaction.log` | transaction-logger, [`TransactionLogListener.java`](../../../services/transaction-logger/src/main/java/com/processing/transactionlogger/listener/TransactionLogListener.java) |
| card-management | [`OutboxEventProcessorImpl.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/OutboxEventProcessorImpl.java) | `smp.card-events`, ключ `card.<ИмяСобытия>` | notification-service, [`CardEventListener.java`](../../../services/notification-service/src/main/java/com/processing/notification/listener/CardEventListener.java) |

Подробная топология с очередями и DLQ — в [`a5-rabbitmq-topology.md`](a5-rabbitmq-topology.md).

## Чего не хватало в проекте и что добавлено

В репозитории есть [`docs/architecture-diagram.puml`](../../../docs/architecture-diagram.puml)
и mermaid-схема в [`docs/architecture.md`](../../../docs/architecture.md). Проблемы обеих:

1. **sync и async не различаются** — в `.puml` все связи нарисованы одинаковыми
   стрелками `-->`, разметки типа связи нет вообще. По такой схеме невозможно понять,
   где проверять контракт, а где доставку сообщения;
2. **outbox не показан** — у `card-management` нарисована прямая публикация в RabbitMQ,
   хотя в коде сервис пишет событие в таблицу `outbox_event`, а публикует его позже
   отдельный планировщик;
3. **не сверено с `docker-compose.yaml`** — в схеме фигурируют «11 сервисов», тогда
   как в compose-файле в профиле по умолчанию 12 контейнеров, из них 10 сервисных;
4. **обходные пути не отражены** — ни прямой вызов `terminal-simulator → card-management`,
   ни WebSocket мимо Gateway на схемах не видны.

Добавлено: разметка sync/async, outbox как отдельный шаг, сверка состава и портов с
compose-файлом и `.env.example`, обходные связи, таблица «какой сервис с какой
инфраструктурой работает».
