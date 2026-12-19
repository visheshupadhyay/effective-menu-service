# Kafka Can Deliver Yesterday's Menu. Customers Should Not See It.

> An independent, customer-facing read service inspired by Delivery Hero's
> published restaurant-chain catalog challenge. It is a bounded engineering MVP,
> not a representation of Delivery Hero's production system.

A customer asks for a Burger menu. Catalog has accepted two price changes:

| Catalog event | Burger price |
| --- | ---: |
| Version 7 | EUR 10 |
| Version 8 | EUR 12 |

Version 8 reaches this service first. Later, Kafka redelivers version 7.
Arrival order is not business order. If the read model blindly accepts the
late event, customers see EUR 10 again.

This service protects the newest safely materialized state it knows about. It
does not make Catalog updates synchronous, and it does not claim exactly-once
Kafka delivery. It makes duplicate, stale, malformed, and delayed input safe to
handle while still serving one outlet-specific menu to customers.

## Quick Overview

- **Consumes:** versioned Catalog events from Kafka, including a complete
  first-menu event for a newly activated outlet.
- **Owns:** one PostgreSQL-backed effective-menu snapshot per outlet and a
  durable processed-event ledger.
- **Serves:** the customer endpoint at
  GET /api/v1/outlets/{outletId}/menu.
- **Uses Redis carefully:** as a disposable cache-aside copy, never as the
  source of truth.
- **Re-evaluates at read time:** weekly schedules, seasonal availability, and
  bundle eligibility from a customer-safe copy of the stored snapshot.
- **Does not own:** Catalog writes, outlet administration, override
  configuration, or the upstream transactional outbox.

Built with Java 21, Spring Boot, PostgreSQL/Flyway, Kafka, Redis, and
Testcontainers.

## Two paths into one customer menu

The service distinguishes an outlet's first complete state from later changes.

| Catalog event | Read-side behavior |
| --- | --- |
| OUTLET_MENU_INITIALIZED | Creates the first complete outlet snapshot. A late initialization event cannot replace an existing snapshot. |
| MENU_ITEM_CHANGED | Applies a sparse change to an item already known by that outlet. |
| MENU_ITEM_ACTIVATED | May introduce a previously unknown item, but only when the event carries a complete active-item payload. |
| Bundle configuration change | Replaces a bundle structure and can introduce a new bundle root with its complete structure. |

This routing happens in
[MenuItemChangedKafkaConsumer](src/main/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedKafkaConsumer.java).
The consumer reads eventType before choosing the normal item handler or the
dedicated outlet-initialization handler.

## The read-side architecture

Kafka ingestion and customer reads are intentionally separate. PostgreSQL is
the durable source for this service's projection; Redis is a serving
optimization around it.

~~~mermaid
flowchart LR
    subgraph Ingestion["Asynchronous event path"]
        Kafka[Catalog Kafka events] --> Consumer[Kafka consumer]
        Consumer --> Route[Validate and route by event type]
        Route --> Guard[Processed-event and item-version checks]
        Guard --> Snapshot[(PostgreSQL outlet snapshot)]
        Guard --> Ledger[(PostgreSQL processed-event ledger)]
        Snapshot --> Evict[Best-effort Redis eviction]
    end

    subgraph Serving["Customer read path"]
        Customer[Customer] --> Api[GET outlet menu]
        Api --> Cache[Redis cache]
        Cache -->|hit| Rules[Read-time schedule and bundle rules]
        Cache -->|miss or Redis failure| Snapshot
        Snapshot --> Refill[Best-effort cache refill]
        Refill --> Rules
        Rules --> Response[Customer-safe menu response]
    end
~~~

For a fresh event, the snapshot mutation and processed-event record run in one
Spring transaction. Redis eviction is deliberately outside PostgreSQL atomicity:
a failed eviction is recorded and logged, while the durable read model remains
correct and a later cache miss can reload it.

## The engineering decisions behind the service

### 1. Treat duplicate delivery as normal, not exceptional

**What can go wrong?** Kafka consumers can receive the same event again after a
retry, restart, or uncertain acknowledgement. Applying it twice could produce
an unnecessary snapshot write and cache eviction.

**What the service does.** Before reading the snapshot,
DefaultMenuItemChangedEventHandler checks the durable processed_event ledger by
event ID. A known event records a duplicate metric and returns without a
snapshot mutation. The initialization handler applies the same rule before it
creates a first snapshot.

**Why this approach.** In-memory deduplication disappears on restart. A
PostgreSQL ledger survives restarts and participates in the same transaction as
a fresh snapshot update.

**What is not guaranteed.** This is idempotent application behavior, not
exactly-once Kafka delivery. The ledger also grows and needs normal operational
retention planning, which this MVP does not automate.

Relevant implementation and tests: [DefaultMenuItemChangedEventHandler](src/main/java/com/vishesh/effectivemenu/catalog/event/application/DefaultMenuItemChangedEventHandler.java),
[DefaultOutletMenuInitializedEventHandler](src/main/java/com/vishesh/effectivemenu/catalog/event/application/DefaultOutletMenuInitializedEventHandler.java),
[ProcessedEventPersistenceAdapter](src/main/java/com/vishesh/effectivemenu/catalog/event/persistence/ProcessedEventPersistenceAdapter.java),
[DefaultMenuItemChangedEventHandlerTest](src/test/java/com/vishesh/effectivemenu/catalog/event/application/DefaultMenuItemChangedEventHandlerTest.java),
and [DefaultOutletMenuInitializedEventHandlerTest](src/test/java/com/vishesh/effectivemenu/catalog/event/application/DefaultOutletMenuInitializedEventHandlerTest.java).

### 2. Compare versions per item, not per outlet snapshot

**What can go wrong?** The Burger version-7 event can arrive after version 8.
At the same time, a different item in the same outlet menu may legitimately
have version 3. A single global snapshot version cannot decide both cases.

**What the service does.** Each stored item carries internal _catalogVersion
metadata. A late event whose aggregate version is not newer than that item's
last applied version is marked processed and ignored. It does not save a new
snapshot and does not evict the cache. A lower version for Fries is still valid
when Fries itself has not seen a newer event.

**Why this approach.** An outlet snapshot is a container for independently
changing Catalog aggregates. Per-item metadata makes stale-event rejection
precise instead of incorrectly coupling unrelated items.

**What is not guaranteed.** The snapshotVersion is still useful as an
observation of the highest applied version, but it is not a total ordering for
all menu items.

Relevant implementation and tests: [DefaultMenuItemChangedEventHandler](src/main/java/com/vishesh/effectivemenu/catalog/event/application/DefaultMenuItemChangedEventHandler.java),
[MenuItemChangedEventPostgresIntegrationTest](src/test/java/com/vishesh/effectivemenu/snapshot/persistence/MenuItemChangedEventPostgresIntegrationTest.java),
and [MenuItemChangedEventApiEndToEndIntegrationTest](src/test/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedEventApiEndToEndIntegrationTest.java).

### 3. Contain poison events instead of blocking useful work forever

**What can go wrong?** Malformed JSON, an unknown enum, or a missing required
field cannot be safely mapped into a menu. Retrying forever would repeatedly
block that Kafka partition without repairing the payload.

**What the service does.** The consumer validates and maps the payload before
delegating it. Failure is rethrown to Spring Kafka's error handler. The
configured policy makes one original attempt plus four retries, with a
one-second delay. After the fifth failed attempt,
KafkaDeadLetterConfiguration publishes the record to the configured DLT and
increments a DLQ metric.

**Why this approach.** Short, bounded retries can absorb a transient database
or dependency issue. A DLT separates an event that needs investigation from
normal event flow.

**What is not guaranteed.** A DLT is not an automatic repair or replay system.
An operator still needs to inspect the original payload and decide how, or
whether, it should be corrected and replayed.

Relevant implementation and tests: [MenuItemChangedKafkaConsumer](src/main/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedKafkaConsumer.java),
[KafkaConsumerErrorConfiguration](src/main/java/com/vishesh/effectivemenu/config/KafkaConsumerErrorConfiguration.java),
[KafkaDeadLetterConfiguration](src/main/java/com/vishesh/effectivemenu/config/KafkaDeadLetterConfiguration.java),
[KafkaRetryDlqIntegrationTest](src/test/java/com/vishesh/effectivemenu/config/KafkaRetryDlqIntegrationTest.java),
and [MenuItemChangedPoisonEventPostgresKafkaIntegrationTest](src/test/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedPoisonEventPostgresKafkaIntegrationTest.java).

### 4. Let Redis fail without losing the durable menu

**What can go wrong?** Redis can be unavailable, contain expired data, or hold
corrupt JSON while a customer is requesting an outlet menu.

**What the service does.** EffectiveMenuSnapshotService tries Redis first. A
cache miss, Redis exception, or corrupt cached value falls back to the
PostgreSQL snapshot. A successful database read then attempts a cache refill.
Cache write and eviction failures are recorded and logged rather than turning a
durable menu into a customer error.

On a normal cache miss, a short-lived per-outlet Redis lock reduces duplicate
database loads: the lock holder rechecks the cache and rebuilds it; other
requests recheck before falling back after a bounded wait.

**Why this approach.** PostgreSQL is the durable materialized read model;
Redis improves the common case but does not decide correctness.

**What is not guaranteed.** The lock is best-effort coordination, not a
benchmark-proven global single-flight guarantee. During a Redis outage, many
requests can still reach PostgreSQL, increasing load and latency. If both Redis
and the PostgreSQL snapshot are unavailable, the customer request cannot
succeed.

Relevant implementation and tests: [EffectiveMenuSnapshotService](src/main/java/com/vishesh/effectivemenu/snapshot/application/EffectiveMenuSnapshotService.java),
[EffectiveMenuCache](src/main/java/com/vishesh/effectivemenu/snapshot/cache/EffectiveMenuCache.java),
[EffectiveMenuSnapshotServiceTest](src/test/java/com/vishesh/effectivemenu/snapshot/application/EffectiveMenuSnapshotServiceTest.java),
[EffectiveMenuCacheTest](src/test/java/com/vishesh/effectivemenu/snapshot/cache/EffectiveMenuCacheTest.java),
and [EffectiveMenuCacheRedisIntegrationTest](src/test/java/com/vishesh/effectivemenu/snapshot/cache/EffectiveMenuCacheRedisIntegrationTest.java).

### 5. A cached menu is not a clock

**What can go wrong?** Burger is available between 11:00 and 14:00. Its
snapshot is cached at 13:59. At 14:01 the cached JSON is still structurally
valid, but selling the Burger would be wrong.

**What the service does.** The stored snapshot keeps internal schedule and
seasonal metadata. For every customer response, the service deep-copies the
snapshot and evaluates weekly windows and seasonal dates using the outlet's IANA
timezone. A sparse outlet weekday override wins for that weekday; missing
weekday override data inherits the base window. Seasonal ranges are
start-inclusive and end-exclusive.

Outside an active schedule or season, an otherwise visible item remains in the
response with availability false. Internal timing metadata is removed before
the response leaves the service.

**Why this approach.** Cache expiration is a performance rule, not a reliable
business scheduler. Read-time evaluation keeps the returned availability
correct at a time boundary without waiting for another Kafka event or cache
expiry.

**What is not guaranteed.** This adds small request-time work and relies on
valid time metadata carried in the snapshot. It does not make the upstream
Catalog write and downstream response synchronous.

Relevant implementation and tests: [EffectiveMenuSnapshotService](src/main/java/com/vishesh/effectivemenu/snapshot/application/EffectiveMenuSnapshotService.java),
[WeeklyScheduleEvaluator](src/main/java/com/vishesh/effectivemenu/snapshot/schedule/WeeklyScheduleEvaluator.java),
[EffectiveScheduleResolver](src/main/java/com/vishesh/effectivemenu/snapshot/schedule/EffectiveScheduleResolver.java),
[SeasonalAvailabilityEvaluator](src/main/java/com/vishesh/effectivemenu/snapshot/schedule/SeasonalAvailabilityEvaluator.java),
and the schedule tests in [snapshot/schedule](src/test/java/com/vishesh/effectivemenu/snapshot/schedule).

### 6. Make a composed menu as safe as its children

**What can go wrong?** A Burger Meal contains Burger, Fries, and Coke. If Coke
is unavailable, the meal should not look orderable. If Coke becomes hidden,
draft, or archived, showing the meal at all would mislead the customer.

**What the service does.** Bundle structure and child lifecycle metadata are
stored with the outlet snapshot. At read time, the service recursively evaluates
the current top-level child state and nested structure. In this MVP every
carried bundle child is required:

| Child state | Customer result for the parent bundle |
| --- | --- |
| Available and visible | Parent may remain available. |
| Unavailable | Parent remains visible but becomes unavailable. |
| Hidden, draft, or archived | Parent is removed from the customer response. |
| Malformed cyclic stored structure | Parent is treated conservatively as hidden and unavailable. |

Modifiers remain attached to their product snapshot; a bundle child references
that product rather than duplicating its modifier configuration.

**Why this approach.** Catalog validates which composition may be stored.
Effective Menu makes the separate customer-facing decision: whether the
materialized composition is currently safe to show or sell.

**What is not guaranteed.** The read service does not repair malformed bundle
data. Its cycle defense prevents unsafe exposure, while the Catalog service is
the authority that prevents invalid graphs from being configured.

Relevant implementation and tests: [EffectiveMenuSnapshotService](src/main/java/com/vishesh/effectivemenu/snapshot/application/EffectiveMenuSnapshotService.java),
[EffectiveMenuItemSnapshotMapper](src/main/java/com/vishesh/effectivemenu/snapshot/application/EffectiveMenuItemSnapshotMapper.java),
[DefaultMenuItemChangedEventHandlerTest](src/test/java/com/vishesh/effectivemenu/catalog/event/application/DefaultMenuItemChangedEventHandlerTest.java),
and [MenuItemChangedEventApiEndToEndIntegrationTest](src/test/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedEventApiEndToEndIntegrationTest.java).

## Customer behavior at a glance

| Stored or current state | Customer response |
| --- | --- |
| Active and visible | Item is shown. |
| Explicitly unavailable | Item remains visible and unavailable. |
| Outside a weekly or seasonal range | Item remains visible and unavailable. |
| Hidden or draft | Item is not shown. |
| Archived | Item is not shown. |
| Bundle child unavailable | Parent bundle remains visible and unavailable. |
| Bundle child hidden, draft, or archived | Parent bundle is not shown. |

The API strips internal item versions, schedule/seasonal metadata, and bundle
eligibility metadata before returning the response.

## Operational signals

- Readiness includes the application readiness state, PostgreSQL, and a real
  Kafka metadata check. Redis is deliberately excluded because it is not the
  durable read model.
- Liveness is separate from dependency readiness; a running process can remain
  live while it is not ready to serve from PostgreSQL.
- GET /actuator/effective-menu exposes counters for processed, duplicate,
  stale, failed, and DLT events, cache hits/misses/failures/evictions, and
  propagation lag.

Relevant implementation and tests: [KafkaHealthIndicator](src/main/java/com/vishesh/effectivemenu/monitoring/KafkaHealthIndicator.java),
[EffectiveMenuMetricsEndpoint](src/main/java/com/vishesh/effectivemenu/monitoring/EffectiveMenuMetricsEndpoint.java),
[KafkaHealthIndicatorTest](src/test/java/com/vishesh/effectivemenu/monitoring/KafkaHealthIndicatorTest.java),
and [EffectiveMenuOperationalMetricsTest](src/test/java/com/vishesh/effectivemenu/monitoring/EffectiveMenuOperationalMetricsTest.java).

## Engineering evidence

| Question | Evidence |
| --- | --- |
| Can a duplicate event mutate a snapshot twice? | [DefaultMenuItemChangedEventHandlerTest](src/test/java/com/vishesh/effectivemenu/catalog/event/application/DefaultMenuItemChangedEventHandlerTest.java) and [DefaultOutletMenuInitializedEventHandlerTest](src/test/java/com/vishesh/effectivemenu/catalog/event/application/DefaultOutletMenuInitializedEventHandlerTest.java) |
| Can a stale event regress a customer response? | [MenuItemChangedEventPostgresIntegrationTest](src/test/java/com/vishesh/effectivemenu/snapshot/persistence/MenuItemChangedEventPostgresIntegrationTest.java) and [MenuItemChangedEventApiEndToEndIntegrationTest](src/test/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedEventApiEndToEndIntegrationTest.java) |
| Can poison input reach the DLT without changing the snapshot? | [MenuItemChangedPoisonEventPostgresKafkaIntegrationTest](src/test/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedPoisonEventPostgresKafkaIntegrationTest.java) |
| Can Redis failure preserve a customer response when PostgreSQL is healthy? | [EffectiveMenuSnapshotServiceTest](src/test/java/com/vishesh/effectivemenu/snapshot/application/EffectiveMenuSnapshotServiceTest.java) and [EffectiveMenuCacheRedisIntegrationTest](src/test/java/com/vishesh/effectivemenu/snapshot/cache/EffectiveMenuCacheRedisIntegrationTest.java) |
| Do concurrent cache misses limit duplicate database work? | [EffectiveMenuSnapshotServiceTest](src/test/java/com/vishesh/effectivemenu/snapshot/application/EffectiveMenuSnapshotServiceTest.java) |
| Are schedule boundaries, timezone conversion, and DST covered? | [WeeklyScheduleEvaluatorTest](src/test/java/com/vishesh/effectivemenu/snapshot/schedule/WeeklyScheduleEvaluatorTest.java) |
| Does a hidden or unavailable bundle child affect the parent correctly? | [EffectiveMenuSnapshotServiceTest](src/test/java/com/vishesh/effectivemenu/snapshot/application/EffectiveMenuSnapshotServiceTest.java) and [MenuItemChangedEventApiEndToEndIntegrationTest](src/test/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedEventApiEndToEndIntegrationTest.java) |
| Can an outlet receive its first complete customer snapshot? | [DefaultOutletMenuInitializedEventHandlerTest](src/test/java/com/vishesh/effectivemenu/catalog/event/application/DefaultOutletMenuInitializedEventHandlerTest.java) and [MenuItemChangedEventApiEndToEndIntegrationTest](src/test/java/com/vishesh/effectivemenu/catalog/event/infrastructure/MenuItemChangedEventApiEndToEndIntegrationTest.java) |

## Trade-offs made explicit

| Decision | Alternative | Trade-off accepted here |
| --- | --- | --- |
| Per-item Catalog versions | One global snapshot version | More per-item metadata, correct stale checks for independently changing items. |
| Durable processed-event ledger | In-memory duplicate tracking | Extra PostgreSQL storage, duplicate safety across restarts. |
| PostgreSQL read model | Query Catalog for every customer request | Eventual consistency, independent customer-serving data. |
| Redis cache-aside | Read PostgreSQL on every request | Invalidation and fallback complexity, faster common-case reads. |
| Runtime availability evaluation | Use cache TTL as a scheduler | Small request-time work, correct behavior at schedule and seasonal boundaries. |
| Bounded Kafka retry plus DLT | Retry poison input forever | Requires operational follow-up, prevents endless retry loops. |

These are retrospective engineering trade-offs, not claims that every
production system should make the same choices.

## Run and explore

Requirements: Java 21, Maven, and Docker Desktop for the full local platform.

~~~powershell
cd effective-menu-service
mvn test
~~~

For the complete two-service environment, use the
[Platform Integration repository](https://github.com/visheshupadhyay/deliveryhero-platform-integration):

~~~powershell
cd ..\deliveryhero-platform-integration
docker compose up -d --build

# Shared menu changes, sparse outlet overrides, and customer-facing results.
.\scripts\demo-happy-path.ps1 -Auto

# Redis fallback, Kafka recovery, duplicate delivery, stale events, and DB readiness.
.\scripts\demo-failure-scenarios.ps1 -Auto

# Customer-facing bundle eligibility with unavailable and hidden children.
.\scripts\demo-composed-menu-non-happy-path.ps1 -Auto
~~~

The integration repository owns the complete platform story and terminal
demonstrations. The upstream
[Catalog Command Service](https://github.com/visheshupadhyay/global-food-catalog-platform)
owns write-side validation and durable event publication. This README stays
focused on the read-side work that turns asynchronous input into a safe customer
response.
