# Effective Menu Service

This is the read side of the food-catalog system. Catalog owns menu changes; this service turns those Kafka events into the outlet-specific menu a customer can safely read.

I built it to explore the uncomfortable parts of that split: an event can arrive twice, arrive late, be malformed, or arrive while Redis is unavailable. The customer should still see the newest safe menu that this service has durably materialized.

## The job of this service

```text
Catalog outbox
  -> Kafka event
  -> Effective Menu PostgreSQL snapshot
  -> Redis cache-aside copy
  -> GET /api/v1/outlets/{outletId}/menu
```

This service owns its own PostgreSQL snapshot and never queries Catalog's database. Redis is a rebuildable serving cache, not the source of truth.

There are two ways a snapshot changes:

- a normal menu-item event updates one item already known by an outlet;
- an `OUTLET_MENU_INITIALIZED` event creates the first complete snapshot when a new outlet becomes active.

## A quick example: Burger v7 arrives after Burger v8

Suppose version 7 says a burger costs `10`, and version 8 says it costs `12`. Kafka can redeliver version 7 later. If the consumer simply trusted arrival order, the customer menu would incorrectly return to `10`.

[`DefaultMenuItemChangedEventHandler`](src/main/java/com/vishesh/effectivemenu/catalog/event/application/DefaultMenuItemChangedEventHandler.java) handles this in two layers:

1. `processed_event` records an event ID after it has been dealt with, so an exact duplicate does no work.
2. Each item stores its own `_catalogVersion`, so an older event is marked as processed but cannot overwrite a newer item or evict its cache key.

Using an item version matters because an outlet snapshot contains many items. One item's high version must not reject a valid lower version for a different item.

The relevant proof lives in [`DefaultMenuItemChangedEventHandlerTest`](src/test/java/com/vishesh/effectivemenu/catalog/event/application/DefaultMenuItemChangedEventHandlerTest.java) and [`MenuItemChangedEventApiEndToEndIntegrationTest`](src/test/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedEventApiEndToEndIntegrationTest.java).

## The hard parts I chose to solve

### A new outlet needs a complete menu, not a price patch

A normal event such as "Burger price changed" assumes the outlet's snapshot already exists. A new outlet has no snapshot, so it needs a different event.

[`MenuItemChangedKafkaConsumer`](src/main/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedKafkaConsumer.java) reads `eventType` before deserializing the payload. `OUTLET_MENU_INITIALIZED` is routed to [`DefaultOutletMenuInitializedEventHandler`](src/main/java/com/vishesh/effectivemenu/catalog/event/application/DefaultOutletMenuInitializedEventHandler.java); ordinary events go to the normal handler.

The initialization handler creates the first snapshot from the complete menu, records the processed event, and evicts any old cache key. A duplicate initialization event does nothing. A differently identified initialization event that arrives late also does not replace an existing snapshot, because it could be older than later item changes.

### A poison event should not freeze the consumer

Bad JSON, a missing status, or an invalid enum should not be partly applied to a customer menu. The consumer fails the record normally, which lets Spring Kafka's error handler retry it.

[`KafkaConsumerErrorConfiguration`](src/main/java/com/vishesh/effectivemenu/config/KafkaConsumerErrorConfiguration.java) gives a record one original attempt plus four retries with a one-second delay. If all five attempts fail, [`KafkaDeadLetterConfiguration`](src/main/java/com/vishesh/effectivemenu/config/KafkaDeadLetterConfiguration.java) sends it to the configured dead-letter topic and records a metric.

That is a containment mechanism, not automatic repair. A dead-letter record still needs an operator to inspect it and decide what a correct replay means.

### Redis should make the common case quicker, never decide correctness

[`EffectiveMenuSnapshotService`](src/main/java/com/vishesh/effectivemenu/snapshot/application/EffectiveMenuSnapshotService.java) first looks in Redis. On a cache miss, corrupt cache entry, or Redis failure, it falls back to the durable PostgreSQL snapshot and tries to refill the cache.

[`EffectiveMenuCache`](src/main/java/com/vishesh/effectivemenu/snapshot/cache/EffectiveMenuCache.java) also provides a short per-outlet Redis lock. The lock owner rebuilds a missed cache entry while other requests recheck the cache. It is best-effort coordination, not a distributed correctness guarantee: when Redis itself is unavailable, requests may still fall back to PostgreSQL.

This behaviour is covered by [`EffectiveMenuSnapshotServiceTest`](src/test/java/com/vishesh/effectivemenu/snapshot/application/EffectiveMenuSnapshotServiceTest.java) and [`EffectiveMenuCacheRedisIntegrationTest`](src/test/java/com/vishesh/effectivemenu/snapshot/cache/EffectiveMenuCacheRedisIntegrationTest.java). The concurrency proof is a focused unit test, not a production-load benchmark.

### A cache entry cannot be the clock

Consider a burger available between 11:00 and 14:00. A cached snapshot written at 13:59 is still structurally valid at 14:01, but the burger should no longer be orderable.

The service keeps schedule and seasonal metadata in its stored snapshot, makes a safe copy on every customer request, and evaluates it with [`WeeklyScheduleEvaluator`](src/main/java/com/vishesh/effectivemenu/snapshot/schedule/WeeklyScheduleEvaluator.java), [`EffectiveScheduleResolver`](src/main/java/com/vishesh/effectivemenu/snapshot/schedule/EffectiveScheduleResolver.java), and [`SeasonalAvailabilityEvaluator`](src/main/java/com/vishesh/effectivemenu/snapshot/schedule/SeasonalAvailabilityEvaluator.java). This happens even when the snapshot came from Redis.

An inactive schedule or season leaves an otherwise visible item in the response with `availability: false`. Cache TTL is therefore not used as a business scheduler.

### A bundle is only as sellable as its required children

Bundle state is carried in the materialized menu. At customer-read time, the service also checks the current state of required children:

- a required child that is unavailable leaves the bundle visible but unavailable;
- a required child that is hidden, draft, or archived removes the parent bundle from the customer response.

The recursive evaluation defends against malformed cyclic stored JSON. See the bundle cases in [`EffectiveMenuSnapshotServiceTest`](src/test/java/com/vishesh/effectivemenu/snapshot/application/EffectiveMenuSnapshotServiceTest.java) and [`MenuItemChangedEventApiEndToEndIntegrationTest`](src/test/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedEventApiEndToEndIntegrationTest.java).

## What a customer sees

| Stored state | Customer response |
|---|---|
| Active and visible | Item is shown. |
| Explicitly unavailable | Item remains visible, marked unavailable. |
| Outside active weekly/seasonal range | Item remains visible, marked unavailable. |
| Hidden or draft | Item is not shown. |
| Archived | Item is not shown. |
| Required bundle child unavailable | Parent bundle is visible but unavailable. |
| Required bundle child hidden/draft/archived | Parent bundle is not shown. |

The read service removes internal fields such as item versions, schedule metadata, seasonal metadata, and bundle eligibility metadata before returning the customer response.

## Evidence in the codebase

| Question | Starting point |
|---|---|
| How are normal and onboarding events routed? | [`MenuItemChangedKafkaConsumerTest`](src/test/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedKafkaConsumerTest.java) |
| What prevents stale or duplicate changes? | [`DefaultMenuItemChangedEventHandlerTest`](src/test/java/com/vishesh/effectivemenu/catalog/event/application/DefaultMenuItemChangedEventHandlerTest.java) |
| Does first-time outlet initialization work? | [`DefaultOutletMenuInitializedEventHandlerTest`](src/test/java/com/vishesh/effectivemenu/catalog/event/application/DefaultOutletMenuInitializedEventHandlerTest.java) |
| What happens to malformed Kafka input? | [`KafkaRetryDlqIntegrationTest`](src/test/java/com/vishesh/effectivemenu/config/KafkaRetryDlqIntegrationTest.java) and [`MenuItemChangedPoisonEventPostgresKafkaIntegrationTest`](src/test/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedPoisonEventPostgresKafkaIntegrationTest.java) |
| Do events reach the persisted menu and customer API? | [`MenuItemChangedEventApiEndToEndIntegrationTest`](src/test/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedEventApiEndToEndIntegrationTest.java) |
| Do schedules, seasons, and inherited windows evaluate correctly? | [`snapshot/schedule`](src/test/java/com/vishesh/effectivemenu/snapshot/schedule) |

## Run it locally

Requirements: Java 21, Maven, and Docker Desktop.

```powershell
cd effective-menu-service
mvn test
```

Start the complete local environment from the sibling integration repository:

```powershell
cd ..\deliveryhero-platform-integration
docker compose up -d --build
curl.exe -s http://localhost:8081/actuator/health/readiness
curl.exe -s http://localhost:8081/api/v1/outlets/1/menu
```

The [Dockerfile](Dockerfile) builds the application image. Flyway migrations live in [`src/main/resources/db/migration`](src/main/resources/db/migration); the service owns both `effective_menu_snapshot` and `processed_event`.

## Running and observing it

- Readiness requires the application readiness state, PostgreSQL, and Kafka. Redis is intentionally excluded because it is not the source of truth.
- Liveness is separate from dependency readiness.
- `/actuator/effective-menu` exposes processed, duplicate, stale, consumer-failure, DLQ, cache hit/miss/failure/eviction, and propagation-lag values.
- [`KafkaHealthIndicator`](src/main/java/com/vishesh/effectivemenu/monitoring/KafkaHealthIndicator.java) checks broker metadata, so readiness tests broker reachability rather than only a configured host string.
