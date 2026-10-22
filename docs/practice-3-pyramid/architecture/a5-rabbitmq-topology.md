# А5. Топология RabbitMQ

Карта очередей: кто публикует, через какой обменник, по какому ключу, кто читает и
куда попадает сообщение, если обработать его не удалось.

## Диаграмма

```mermaid
flowchart LR
    subgraph PUB["Публикуют"]
        SW["switch<br/>LoggerClient"]
        OUT["card-management<br/>OutboxEventProcessorImpl<br/>планировщик раз в 1000 мс"]
    end

    subgraph BROKER["RabbitMQ 3.13"]
        EX1{{"smp.transactions<br/>topic, durable"}}
        Q1["transaction-log<br/>durable"]
        DLX1{{"smp.transactions.dlx<br/>direct"}}
        DQ1["transaction-log-dlq<br/>TTL 60 000 мс"]

        EX2{{"smp.card-events<br/>topic, durable"}}
        Q2["card-notifications<br/>durable"]
        DLX2{{"smp.card-events.dlx<br/>direct"}}
        DQ2["card-notifications-dlq<br/>TTL 60 000 мс"]
    end

    subgraph SUB["Читают"]
        LOG["transaction-logger<br/>TransactionLogListener"]
        NOTE["notification-service<br/>CardEventListener"]
    end

    DB1[("таблица transactions")]
    DB2[("таблица card_notifications")]
    WS(["WebSocket /ws/transactions"])

    SW -->|"ключ transaction.log"| EX1
    EX1 -->|"привязка transaction.log"| Q1
    Q1 --> LOG
    LOG --> DB1
    LOG --> WS
    Q1 -.->|"dead letter"| DLX1
    DLX1 --> DQ1

    OUT -->|"ключ card.ИмяСобытия"| EX2
    EX2 -->|"привязка card.*"| Q2
    Q2 --> NOTE
    NOTE --> DB2
    Q2 -.->|"dead letter"| DLX2
    DLX2 --> DQ2

    classDef ex fill:#f3e8fd,stroke:#8b5bd4,color:#2e1750
    classDef q fill:#e8f0fe,stroke:#5b8def,color:#17304f
    classDef dq fill:#fdeaea,stroke:#d05454,color:#5a1414
    classDef svc fill:#e8f5e9,stroke:#49a05a,color:#123d20
    class EX1,EX2,DLX1,DLX2 ex
    class Q1,Q2 q
    class DQ1,DQ2 dq
    class SW,OUT,LOG,NOTE svc
```

## Таблица топологии

| Обменник | Тип | Ключ маршрутизации | Очередь | Потребитель |
|---|---|---|---|---|
| `smp.transactions` | topic, durable | `transaction.log` | `transaction-log` | [`TransactionLogListener`](../../../services/transaction-logger/src/main/java/com/processing/transactionlogger/listener/TransactionLogListener.java) |
| `smp.transactions.dlx` | direct | `transaction-log` | `transaction-log-dlq` | нет |
| `smp.card-events` | topic, durable | публикуется `card.<ИмяСобытия>`, привязка по шаблону `card.*` | `card-notifications` | [`CardEventListener`](../../../services/notification-service/src/main/java/com/processing/notification/listener/CardEventListener.java) |
| `smp.card-events.dlx` | direct | `card-notifications` | `card-notifications-dlq` | нет |

Объявления топологии:

- [`switch/config/RabbitMQConfig.java`](../../../services/switch/src/main/java/com/processing/config/RabbitMQConfig.java) — полная топология транзакций вместе с очередью отбракованных сообщений;
- [`transaction-logger/config/RabbitMQConfig.java`](../../../services/transaction-logger/src/main/java/com/processing/transactionlogger/config/RabbitMQConfig.java) — обменник, очередь и привязка;
- [`card-management/config/RabbitMQConfig.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/config/RabbitMQConfig.java) — топология карточных событий, преобразователь сообщений в JSON;
- [`notification-service/config/RabbitMQConfig.java`](../../../services/notification-service/src/main/java/com/processing/notification/config/RabbitMQConfig.java) — зеркало той же топологии.

## Какие события ходят по второй очереди

Ключ маршрутизации строится как `card.` плюс имя класса события. Фактически публикуются:

`card.CardServiceCreationEvent`, `card.CardServicePatchEvent`,
`card.CardServiceDeletionEvent`, `card.CardServiceReserveEvent`,
`card.CardServiceRollbackEvent`, `card.CardsBatchGeneratedEvent`,
`card.CardServiceBulkUpdateEvent`.

Подписка идёт по шаблону `card.*`, то есть очередь получает все перечисленные типы.
Подписчик складывает их в таблицу `card_notifications` целиком, в поле типа `JSONB`.

## Параметры из конфигурации

| Параметр | Значение | Где задан |
|---|---|---|
| Интервал опроса outbox | 1000 мс | [`card-management/application.properties`](../../../services/card-management/src/main/resources/application.properties), `app.outbox.interval-ms` |
| Число попыток публикации события | 3, затем статус `FAILED` | там же, `app.outbox.max-retry-count` |
| Время жизни в очереди отбракованных | 60 000 мс | `RabbitMQConfig` обоих сервисов |
| Режим подтверждений публикации | `correlated` | [`switch/application.yml`](../../../services/switch/src/main/resources/application.yml), [`card-management/application.properties`](../../../services/card-management/src/main/resources/application.properties) |
| Возврат неотмаршрутизированных сообщений | включён | там же |
| Доверие при десериализации | только у `transaction-logger` | [`docker-compose.yaml`](../../../docker-compose.yaml) |

## Чего не хватало в проекте и что добавлено

В [`docs/architecture.md`](../../../docs/architecture.md) топология описана **таблицей и
текстом, но не нарисована**. Из таблицы не видно, что путь сообщения состоит из четырёх
звеньев и что у каждой очереди есть своя запасная.

Кроме того, при сверке с кодом нашлись четыре расхождения с описанием:

**1. Подтверждения публикации настроены, но не используются.** В документации сказано,
что Switch ждёт подтверждения от брокера 2 секунды и при неудаче откатывает
резервирование. В коде режим `correlated` включён, но обработчика подтверждений нет
нигде — ни `ConfirmCallback`, ни `CorrelationData`, ни ожидания. Публикация вызывается
и сразу считается успешной. Откат срабатывает только на синхронном исключении, то есть
когда брокер недоступен прямо в момент отправки.

**2. Ограничение «до трёх попыток доставки» не работает.** У обеих очередей задан
аргумент `x-max-delivery` со значением 3. Такого аргумента в RabbitMQ не существует:
настоящий называется `x-delivery-limit` и работает только для очередей типа quorum, а
здесь очереди классические. Настроек повторной доставки на стороне подписчиков тоже
нет. То есть механизма, который после трёх неудач отправит сообщение в запасную
очередь, в системе нет — запасные очереди объявлены, но попасть в них сообщение может
только при явном отказе подписчика без повторной постановки.

**3. Запасная очередь транзакций объявляется только одной стороной.** Обменник
`smp.transactions.dlx` и очередь `transaction-log-dlq` создаёт исключительно Switch.
У `transaction-logger` в конфигурации объявлены константы с их именами, но бинов нет,
хотя комментарий в классе утверждает, что конфигурация зеркалит сторону Switch. Для
карточных событий зеркалирование сделано честно — обе стороны объявляют одно и то же.

**4. Повторы публикации событий идут без нарастающей задержки.** В документации — «retry
с экспоненциальным backoff». В коде интервал постоянный: планировщик просыпается раз в
секунду и берёт все события, у которых меньше трёх неудачных попыток. Само число
попыток описано верно.

Добавлено: визуализация обеих цепочек целиком, включая запасные очереди; перечень
реальных ключей маршрутизации; таблица параметров со ссылками на конфигурацию;
четыре расхождения выше.
