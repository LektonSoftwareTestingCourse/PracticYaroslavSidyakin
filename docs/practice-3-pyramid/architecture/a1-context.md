# А1. C4 Level 1 — Context

Границы СМП и то, что находится снаружи: кто инициирует работу системы и по какому
протоколу входит.

## Диаграмма

```mermaid
flowchart TB
    subgraph EXT["Внешние акторы"]
        OPER["Оператор процессинга<br/>браузер"]
        POS["POS-терминал<br/>внешняя касса"]
        MERCH["Мерчант и эквайрер<br/>внешняя система"]
        QA["Тестовый клиент<br/>curl, e2e-прогон"]
        PROM["Prometheus<br/>профиль observability"]
    end

    SMP["СМП<br/>Симулятор процессингового центра<br/>12 контейнеров: 10 сервисов, PostgreSQL, RabbitMQ"]

    OPER -->|"HTTP :3000 — SPA, REST через nginx"| SMP
    OPER -.->|"WebSocket /ws/transactions — поток транзакций"| SMP
    POS -->|"HTTP POST :8080 /api/transactions"| SMP
    MERCH -->|"HTTP POST :8080 /api/transactions"| SMP
    QA -->|"HTTP :8080 /api/** и прямые порты сервисов"| SMP
    PROM -->|"HTTP GET /actuator/prometheus — опрос метрик"| SMP

    classDef actor fill:#e8f0fe,stroke:#5b8def,color:#17304f
    classDef system fill:#fff4e5,stroke:#e08b2f,color:#53330a
    class OPER,POS,MERCH,QA,PROM actor
    class SMP system
```

Сплошная линия — синхронный запрос-ответ, пунктир — постоянное соединение с потоком
событий от системы к клиенту.

## Чем подтверждается

| Элемент диаграммы | Где в коде |
|---|---|
| Единственная точка входа для транзакций | [`services/gateway/src/main/resources/application.yml`](../../../services/gateway/src/main/resources/application.yml) — маршрут `id: switch`, `Path=/api/transactions`, `Method=POST` |
| Вход браузера на `:3000`, проксирование `/api/` на Gateway | [`services/dashboard/nginx.conf`](../../../services/dashboard/nginx.conf) — `location /api/` → `proxy_pass http://gateway:8080` |
| WebSocket в обход Gateway | [`services/dashboard/nginx.conf`](../../../services/dashboard/nginx.conf) — `location /ws/` → `proxy_pass http://transaction-logger:8080`; [`WebSocketConfig.java`](../../../services/transaction-logger/src/main/java/com/processing/transactionlogger/websocket/WebSocketConfig.java) — эндпоинт `/ws/transactions` |
| Клиент SPA | [`services/dashboard/src/api/client.ts`](../../../services/dashboard/src/api/client.ts), хуки `useStats`, `useTransactions`, `useExportCsv` |
| Терминал как источник транзакций | [`GatewayClient.java`](../../../services/terminal-simulator/src/main/java/com/processing/terminalsimulator/client/GatewayClient.java) — `POST ${gateway.url}/api/transactions` |
| Мерчант как источник транзакций | [`GatewayClient.java`](../../../services/merchant-acquirer/src/main/java/com/processing/merchantacquirer/client/GatewayClient.java) — `POST /api/transactions`, до 3 повторов при 429 |
| Prometheus как внешний потребитель | [`infra/prometheus/prometheus.yml`](../../../infra/prometheus/prometheus.yml) — scrape `/actuator/prometheus` у семи сервисов |
| Профиль observability отключён по умолчанию | [`docker-compose.yaml`](../../../docker-compose.yaml) — `profiles: [observability]` у prometheus, grafana, loki, promtail, autoscaler |

## Чего не хватало в проекте и что добавлено

В [`docs/architecture.md`](../../../docs/architecture.md) есть общая схема всех сервисов,
но **Context-диаграммы в ней нет**: граница «СМП против внешнего мира» нигде не
проведена, акторы и протоколы входа не перечислены. Схема сразу показывает внутренности,
смешивая внешние и внутренние взаимодействия.

Добавлено: явная граница системы, пять внешних акторов с указанием протокола входа,
различие постоянного WebSocket-соединения и обычных запросов, а также оговорка, что
два «внешних» актора физически эмулируются контейнерами стенда.
