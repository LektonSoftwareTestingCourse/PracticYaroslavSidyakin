# А6. State-transition — состояния сущностей

Состояния и переходы трёх сущностей, у которых есть жизненный цикл. Каждый переход —
это готовый тест-кейс, а каждый невозможный переход — проверка на запрет.

## Карта

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: POST /api/cards<br/>статус задан жёстко
    [*] --> ACTIVE_GEN: POST /api/cards/generate<br/>95 процентов
    [*] --> INACTIVE_GEN: генерация, 3 процента
    [*] --> BLOCKED_GEN: генерация, остаток

    ACTIVE_GEN --> ACTIVE
    INACTIVE_GEN --> INACTIVE
    BLOCKED_GEN --> BLOCKED

    ACTIVE --> INACTIVE: PATCH или bulk-update
    ACTIVE --> BLOCKED: PATCH или bulk-update
    ACTIVE --> EXPIRED: PATCH или bulk-update
    INACTIVE --> ACTIVE: PATCH или bulk-update
    INACTIVE --> BLOCKED: PATCH или bulk-update
    BLOCKED --> ACTIVE: PATCH или bulk-update
    BLOCKED --> INACTIVE: PATCH или bulk-update
    EXPIRED --> ACTIVE: PATCH или bulk-update

    ACTIVE --> DELETED: DELETE /api/cards/PAN
    INACTIVE --> DELETED: DELETE /api/cards/PAN
    BLOCKED --> DELETED: DELETE /api/cards/PAN
    EXPIRED --> DELETED: DELETE /api/cards/PAN

    DELETED --> [*]: терминальное состояние

    note right of ACTIVE
        единственное состояние,
        из которого разрешено
        резервирование средств
    end note

    note right of DELETED
        обратного перехода нет;
        запись невидима для всех
        выборок из-за фильтра
        на уровне сущности
    end note
```

### Правила переходов

| Из | В | Чем вызывается | Ограничения |
|---|---|---|---|
| нет | `ACTIVE` | `POST /api/cards` | статус зашит в коде, задать другой при создании нельзя |
| нет | `ACTIVE` / `INACTIVE` / `BLOCKED` | `POST /api/cards/generate` | доли 95 / 3 / остаток; `EXPIRED` при генерации не выдаётся |
| любое кроме `DELETED` | любое из четырёх | `PATCH /api/cards/{pan}`, `POST /api/cards/bulk-update` | принимается только тип без `DELETED`; при отрицательных лимитах или месячном меньше дневного — отказ 400 |
| любое кроме `DELETED` | `DELETED` | `DELETE /api/cards/{pan}` | повторное удаление даёт 409 либо 404, смотря успела ли запись стать невидимой |
| `DELETED` | — | — | **терминальное**: метода возврата нет |
| `ACTIVE` | `ACTIVE`, меняется баланс | `POST /api/cards/{pan}/reserve` | при статусе не `ACTIVE` — отказ 409; при нехватке средств — 402; при повторном `rrn` — 409 |
| любое | то же, баланс растёт | `POST /api/cards/{pan}/rollback` | **статус не проверяется** — откат возможен даже по неактивной карте |

## Резервирование средств

```mermaid
stateDiagram-v2
    [*] --> RESERVED: POST /api/cards/PAN/reserve<br/>карта ACTIVE, средств хватает
    RESERVED --> ROLLED_BACK: POST /api/cards/PAN/rollback
    ROLLED_BACK --> [*]: терминальное

    note right of RESERVED
        баланс карты уменьшен,
        rrn уникален в паре с PAN
    end note

    note right of ROLLED_BACK
        баланс восстановлен,
        создана запись отката;
        повторный откат даёт 409
    end note
```

## Событие в outbox

```mermaid
stateDiagram-v2
    [*] --> PENDING: событие записано в таблицу<br/>в одной транзакции с изменением карты
    PENDING --> PROCESSED: публикация в обменник удалась
    PENDING --> PENDING: ошибка публикации,<br/>счётчик попыток плюс один
    PENDING --> FAILED: счётчик достиг трёх
    PROCESSED --> [*]
    FAILED --> [*]: из обработки выпадает навсегда
```

Планировщик забирает только записи со статусом `PENDING` и счётчиком попыток меньше
трёх. Интервал между попытками постоянный — одна секунда.

## Жизненный цикл транзакции

```mermaid
stateDiagram-v2
    [*] --> APPROVED: все проверки пройдены,<br/>средства зарезервированы
    [*] --> DECLINED: любая проверка не пройдена,<br/>либо сбой зависимости
    APPROVED --> [*]: запись в журнале
    DECLINED --> [*]: запись в журнале
```

**Здесь расхождение с заданием и документацией.** Ожидалось три состояния, включая
`ROLLED_BACK`. В коде тип статуса транзакции содержит **ровно два значения** —
`APPROVED` и `DECLINED`, и это закреплено ограничением на уровне таблицы в базе.
Состояние `ROLLED_BACK` существует только у резервирования, не у транзакции.

Практическое следствие: когда откат всё-таки происходит, в журнал попадает транзакция
со статусом `DECLINED` и кодом 96 — отличить её от обычного отказа можно только по
коду ответа, отдельного состояния для отката нет.

## Чем подтверждается

| Элемент | Где в коде |
|---|---|
| Пять значений статуса карты | [`models/CardStatus.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/CardStatus.java) |
| Четыре значения во внешнем контракте, без удалённого | [`dto/cardmanagement/CardModelStatus.java`](../../../services/common/src/main/java/com/processing/common/dto/cardmanagement/CardModelStatus.java) |
| Запрет резерва по неактивной карте, необратимость удаления, правила лимитов | [`models/Card.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/Card.java) — методы `checkStatusOrThrow`, `deleted`, `withData` |
| Невидимость удалённых записей | [`models/CardEntity.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/CardEntity.java) — ограничение выборки на уровне сущности |
| Переходы через обновление и массовое обновление | [`services/CardServiceImpl.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java) — методы `patchCard`, `bulkUpdateStatus`, `deleteCard` |
| Доли статусов при генерации | [`services/CardGeneratorService.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardGeneratorService.java) |
| Два состояния резервирования | [`models/ReservationStatus.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/ReservationStatus.java), [`models/Reservation.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/Reservation.java) |
| Три состояния события outbox | [`models/OutboxEventDataStatus.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/OutboxEventDataStatus.java), [`models/CardOutboxEventData.java`](../../../services/card-management/src/main/java/com/processing/cardmanagement/models/CardOutboxEventData.java) |
| Два состояния транзакции | [`dto/transactionlogger/TransactionStatus.java`](../../../services/common/src/main/java/com/processing/common/dto/transactionlogger/TransactionStatus.java), ограничение в [`V1__create_transactions_table.sql`](../../../services/transaction-logger/src/main/resources/db/migration/V1__create_transactions_table.sql) |
| Проверка срока действия на стороне авторизации | [`services/AuthServiceImpl.java`](../../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java) |

## Чего не хватало в проекте и что добавлено

Диаграмм состояний в репозитории **нет вообще**. Есть перечисления в коде и список
статусов в [`docs/architecture.md`](../../../docs/architecture.md), но ни переходов, ни
того, какие переходы запрещены, нигде не описано.

Добавлено: четыре диаграммы состояний, собранные из перечислений и методов, которые
эти состояния меняют; таблица переходов с ограничениями и кодами отказа; отмечены
необратимость удаления, недостижимость `EXPIRED` при генерации, отсутствие проверки
статуса при откате и расхождение по составу состояний транзакции.
