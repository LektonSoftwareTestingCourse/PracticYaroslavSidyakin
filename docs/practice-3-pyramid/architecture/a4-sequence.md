# А4. Sequence — путь транзакции в трёх сценариях

Порядок вызовов при обработке транзакции. Три сценария, потому что именно в отличиях
между ними лежат самые ценные проверки: что происходит, когда всё хорошо, когда карта
не проходит и когда ломается инфраструктура.

Везде на схемах сплошная стрелка — синхронный вызов с ожиданием ответа, пунктир —
ответ или асинхронная публикация.

## Сценарий 1. Успешная покупка

```mermaid
sequenceDiagram
    autonumber
    participant T as Терминал
    participant G as gateway
    participant S as switch
    participant A as authorization
    participant B as bin-lookup
    participant C as card-management
    participant M as merchant-acquirer
    participant Q as RabbitMQ
    participant L as transaction-logger
    participant W as Дашборд

    T->>G: POST /api/transactions
    Note over G: фильтры: shutdown, rate limit,<br/>валидация, circuit breaker
    G->>S: POST /api/internal/route
    Note over S: нормализация terminalId и merchantId
    S->>S: RoutingService: BIN в issuerId
    S->>A: POST /api/internal/authorize
    A->>C: GET /api/cards/PAN
    C-->>A: карта: статус, лимиты, баланс
    A->>B: GET /api/bin/BIN
    B-->>A: issuerId, bankName
    Note over A: проверки по порядку:<br/>статус, срок, баланс, лимиты
    A->>C: POST /api/cards/PAN/reserve
    Note over C: списание баланса и<br/>запись события в outbox_event
    C-->>A: 200, карта с новым балансом
    A-->>S: APPROVED, код 00, rrn, authCode
    S->>M: POST /api/simulator/merchant/fee
    M-->>S: размер комиссии
    S-)Q: publish в smp.transactions
    S-->>G: APPROVED
    G-->>T: 200 APPROVED

    Note over Q,L: дальше — асинхронно,<br/>клиент ответ уже получил
    Q-)L: очередь transaction-log
    L->>L: сохранение в таблицу transactions
    L-)W: push в WebSocket
```

**Где здесь проходит граница синхронного и асинхронного.** Клиент получает ответ на
шаге 20, а запись в журнале появляется позже — после доставки сообщения и обработки
подписчиком. Это и есть eventual consistency: ответ «одобрено» уже у терминала, а в
поиске транзакций её ещё нет. Тест, который сразу после ответа лезет в
`/api/transactions/search`, будет падать через раз.

Вторая асинхронная ветка не видна на схеме как отдельная стрелка: на шаге 11
`card-management` пишет событие в таблицу `outbox_event`, а публикует его в
`smp.card-events` отдельный планировщик — раз в секунду. До
`notification-service` событие доходит ещё позже.

## Сценарий 2. Отказ

У отказа три разных источника, и важно, что код ответа и место обрыва цепочки у них
отличаются.

```mermaid
sequenceDiagram
    autonumber
    participant T as Терминал
    participant G as gateway
    participant S as switch
    participant A as authorization
    participant C as card-management
    participant Q as RabbitMQ

    rect rgb(255, 244, 229)
    Note over S: Ветка А: неизвестный BIN
    T->>G: POST /api/transactions
    G->>S: POST /api/internal/route
    S->>S: RoutingService бросает UnknownBinException
    Note over S: до authorization дело не доходит
    S-)Q: publish DECLINED в smp.transactions
    S-->>G: DECLINED, код 14, CARD_NOT_FOUND
    G-->>T: 200 DECLINED
    end

    rect rgb(232, 240, 254)
    Note over A: Ветка Б: карта заблокирована
    T->>G: POST /api/transactions
    G->>S: POST /api/internal/route
    S->>A: POST /api/internal/authorize
    A->>C: GET /api/cards/PAN
    C-->>A: карта со статусом BLOCKED
    Note over A: проверка статуса — вторая по порядку,<br/>лимиты и баланс не проверяются
    A-->>S: DECLINED, код 05, CARD_BLOCKED, HTTP 403
    S-)Q: publish DECLINED
    S-->>G: DECLINED
    G-->>T: 200 DECLINED
    end

    rect rgb(243, 232, 253)
    Note over S,A: Ветка В: authorization недоступен
    T->>G: POST /api/transactions
    G->>S: POST /api/internal/route
    S->>A: попытка 1
    A--xS: нет ответа
    S->>A: попытка 2 через 1 с
    A--xS: нет ответа
    S->>A: попытка 3 через 2 с
    A--xS: нет ответа
    Note over S: circuit breaker: 50 процентов отказов<br/>на окне из 10 вызовов размыкает цепь на 30 с
    S-)Q: publish DECLINED
    S-->>G: DECLINED, код 05
    G-->>T: 200 DECLINED
    end
```

**Важная деталь:** при любом отказе клиент получает **HTTP 200** с телом, где
`status = DECLINED`. Контроллер Switch всегда отвечает `ResponseEntity.ok`. Отказ — это
штатный бизнес-результат, а не ошибка протокола. Тест, который проверяет отказ по
коду HTTP, будет неверным: смотреть надо на поле `status` и `responseCode` в теле.

Коды отказа, которые может вернуть `authorization`: `05` — общий отказ или
недоступность, `14` — карта не найдена, `51` — недостаточно средств, `54` — истёк срок,
`61` — превышен лимит, `96` — системная ошибка.

## Сценарий 3. Откат при сбое публикации

Самый интересный сценарий: деньги уже зарезервированы, а записать транзакцию в журнал
не удалось.

```mermaid
sequenceDiagram
    autonumber
    participant T as Терминал
    participant G as gateway
    participant S as switch
    participant A as authorization
    participant C as card-management
    participant Q as RabbitMQ

    T->>G: POST /api/transactions
    G->>S: POST /api/internal/route
    S->>A: POST /api/internal/authorize
    A->>C: GET /api/cards/PAN
    C-->>A: карта пригодна
    A->>C: POST /api/cards/PAN/reserve
    Note over C: баланс уже уменьшен
    C-->>A: 200
    A-->>S: APPROVED, rrn, authCode

    S-xQ: publish — брокер недоступен
    Note over S: LoggerClient поймал AmqpException,<br/>вернул false

    Note over S: откат: одобрено, но не записано
    S->>A: POST /api/internal/rollback<br/>rrn, pan, amount
    A->>C: POST /api/cards/PAN/rollback
    Note over C: резервирование помечено ROLLED_BACK,<br/>баланс восстановлен,<br/>новое событие в outbox
    C-->>A: 200
    A-->>S: APPROVED — откат выполнен

    S-->>G: DECLINED, код 96, System error
    G-->>T: 200 DECLINED
```

**Асимметрия, которую видно только из кода:** откат срабатывает **только если
транзакция была одобрена**. Если публикация не удалась для отклонённой транзакции,
никакого отката и повтора нет — запись просто теряется, а клиент получает свой отказ
как ни в чём не бывало. Это дыра в журналировании: часть отказов может не попасть в
журнал без единого следа.

## Чем подтверждается

| Шаг | Где в коде |
|---|---|
| Фильтры Gateway и порядок их применения | [`validation/TransactionValidationFilter.java`](../../../services/gateway/src/main/java/com/processing/gateway/validation/TransactionValidationFilter.java), [`ratelimit/TransactionRateLimitFilter.java`](../../../services/gateway/src/main/java/com/processing/gateway/ratelimit/TransactionRateLimitFilter.java), [`circuitbreaker/CircuitBreakerFilter.java`](../../../services/gateway/src/main/java/com/processing/gateway/circuitbreaker/CircuitBreakerFilter.java) |
| Переписывание пути на внутренний эндпоинт | [`gateway/application.yml`](../../../services/gateway/src/main/resources/application.yml) — `RewritePath=/api/transactions, /api/internal/route` |
| Весь порядок шагов Switch | [`service/RouteService.java`](../../../services/switch/src/main/java/com/processing/service/RouteService.java) — метод `route` |
| Нормализация полей | [`service/AuthorizationRequestNormalizer.java`](../../../services/switch/src/main/java/com/processing/service/AuthorizationRequestNormalizer.java) |
| Поиск эмитента по BIN и `UnknownBinException` | [`service/RoutingService.java`](../../../services/switch/src/main/java/com/processing/service/RoutingService.java) |
| Повторы и размыкание цепи | [`config/RetryFactory.java`](../../../services/switch/src/main/java/com/processing/config/RetryFactory.java), [`config/CircuitBreakerFactory.java`](../../../services/switch/src/main/java/com/processing/config/CircuitBreakerFactory.java), параметры в [`switch/application.yml`](../../../services/switch/src/main/resources/application.yml) |
| Публикация и обработка сбоя | [`service/LoggerClient.java`](../../../services/switch/src/main/java/com/processing/service/LoggerClient.java) — перехват `AmqpException`, возврат `false` |
| Условие отката | [`service/RouteService.java`](../../../services/switch/src/main/java/com/processing/service/RouteService.java) — проверка «не записано и при этом одобрено» |
| Запрос отката | [`service/AuthorizationClient.java`](../../../services/switch/src/main/java/com/processing/service/AuthorizationClient.java) — метод `rollback` |
| Семь проверок авторизации | [`services/AuthServiceImpl.java`](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java) |
| Откат резервирования | [`services/CardServiceImpl.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java) — метод `rollback` |
| Сохранение и рассылка в WebSocket | [`service/TransactionService.java`](../../../services/transaction-logger/src/main/java/com/processing/transactionlogger/service/TransactionService.java) |
| Ответ всегда 200 | [`controller/RouteController.java`](../../../services/switch/src/main/java/com/processing/controller/RouteController.java) |

## Чего не хватало в проекте и что добавлено

В [`docs/architecture.md`](../../../docs/architecture.md) есть sequence-диаграмма, но она
покрывает **только успешный путь**. Ни отказа, ни отката там нет, хотя обе ветки
полностью реализованы в коде.

Кроме того, в документации описан механизм, которого в коде нет:

- заявлено ожидание подтверждения публикации от брокера с таймаутом 2 секунды — в коде
  никакого ожидания подтверждения нет, откат срабатывает только на синхронном
  исключении при отправке, то есть когда брокер недоступен прямо в момент вызова;
- заявлен откат сообщением `mti = 0400` — такого вызова в коде нет вообще. Метод
  `forReversal`, который ставит `0400`, не вызывается ниоткуда; фактический откат идёт
  обычным запросом `POST /api/internal/rollback` с телом из `rrn`, `pan` и `amount`,
  и поля `mti` в нём нет.

Добавлено: три сценария вместо одного; явная граница между синхронной частью и тем,
что происходит после ответа клиенту; три разные ветки отказа с разными кодами; откат
нарисован так, как он реально работает, а не как описан в документации; отмечено, что
отказы при недоступности брокера теряются без отката.
