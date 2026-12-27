# Tomato Live architecture

[Setup and deployment](README.md) · [Dispatch](#dispatch-and-concurrency) · [Batching](#two-order-trips) · [Tracking](#tracking-and-support)

## System overview

Tomato Live runs as one Spring Boot application. PostgreSQL holds durable state. Controllers validate requests and extract JWT identities, services enforce business rules, and Spring Data repositories handle persistence. The dispatch scheduler and SSE writer run in the same process as the HTTP server.

```mermaid
flowchart LR
    Client[Customer, rider or restaurant] -->|JWT| API[Spring MVC and Security]
    Provider[Payment provider] -->|Signed webhook| API
    API --> Services[Transactional services]
    Services --> DB[(PostgreSQL)]
    Worker[Scheduled dispatch worker] <-->|Jobs and offers| DB
    Services -->|After commit| Streams[SSE writer]
    Streams -->|Tracking| Client
    API --> Support[Support lookup]
    Support -->|Question only| Model[Ollama or Cloudflare Workers AI]
    Support -->|Read only| DB
```

## Identity and order lifecycle

Registration creates customers only. BCrypt protects passwords. Signed JWTs contain a user ID and role. Rider and restaurant records share their owner's user ID. Personal rider routes use the JWT subject and reject mismatching path IDs. Order reads and streams share an ownership check for customer, restaurant, assigned rider or admin.

### Order lifecycle

```text
PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED
```

### Idempotency and pricing

Order creation locks the customer before checking the idempotency key. A unique customer/key pair backs this up. Items and totals are saved together. Prices come from the request in this challenge. A real store would need a trusted menu price source.

### Status permissions

| Actor | Permitted action |
| --- | --- |
| Customer | Cancel an owned order while it is `PLACED`. |
| Restaurant | Accept a paid order, mark it ready or cancel before pickup. |
| Assigned rider | Report pickup and delivery in sequence. |
| Administrator | Follow the same forward sequence or cancel any nonterminal order. |

`DELIVERED` and `CANCELLED` are final. JPA version checks reject competing status writes.

## Payment verification

The webhook reads at most 16 KiB and verifies the timestamp and HMAC-SHA256 over the exact bytes before parsing JSON. A constant-time comparison checks the digest.

A valid payment must match the order amount and event type. The service locks the order, records the unique event and permits a matching replay. Conflicting events are rejected. Recording payment never advances the order automatically.

## Dispatch and concurrency

1. **Queue the order.** The READY transaction inserts a unique dispatch job. A rollback removes both changes. HTTP requests do not wait for rider selection.
2. **Claim work.** The scheduler handles expired offers, then reads up to 20 due jobs. Each job runs in its own transaction. PostgreSQL locks the job and order with `FOR UPDATE ... SKIP LOCKED`. A crash before commit leaves the job retryable.
3. **Select a rider.** PostgreSQL calculates Haversine distances to the restaurant. Candidates must be active, available, within the configured radius and online. An indexed rider/status count excludes DELIVERED and CANCELLED. Previously offered riders are skipped. The nearest eligible rider gets a 30-second offer. With no candidate the job retries every five seconds for up to five attempts.
4. **Accept atomically.** Offers do not reserve capacity. Acceptance locks all member orders in UUID order, then the rider. Under PostgreSQL READ COMMITTED, a waiting request counts active assignments after obtaining the rider lock. It rechecks eligibility and requires every order to be paid, unassigned and READY. A conditional write checks offer ID, owner, primary order, PENDING status and database time. Assignment and offer completion commit together. READY remains unchanged.
5. **Retry eligible orders.** Rejection and expiry serialize on the order. They reopen the existing job only if the order still needs a rider and no pending offer remains. The deadline is enforced even when the scheduler is late.

### Recovery and idle polling

Production polls on startup and while work is pending. An empty queue allows a 30-minute idle check interval. A local committed status or assignment event wakes the next scheduler tick. To run independent workers, set `DISPATCH_IDLE_CHECK=PT0S`. A sleeping host cannot process jobs. PostgreSQL keeps them for restart.

## Two-order trips

A nullable second order foreign key on the offer keeps a single decision, rider and expiry. The worker inspects up to 20 other due paid jobs with destinations, prioritizing a rough coordinate proximity to the pickup. It locks each candidate job and order with SKIP LOCKED and rechecks both offer positions for pending membership. Every application writer must follow this locking protocol. Under contention, skipped partners can receive singles.

### Route comparison

For pickups A and B and destinations a and b, use Haversine distances in kilometres. Check pickup and destination separation first. Compare A → B → a → b with B → A → b → a. Choose the shorter route and require its length to be at most the sum of A → a and B → b plus the detour allowance. The calculation excludes travel to the first pickup, road geometry, traffic and stop times. It does not guarantee a per-customer delay limit.

### Assignment and recovery

The worker tries the first compatible pair with a rider near its first pickup who has two free slots and no prior offer for either order. If no pair qualifies, it tries a single order immediately. Both dispatch jobs complete in the offer creation transaction. Rejection or expiry requeues each still-eligible member independently. An invalid order prevents acceptance of the entire trip. Remaining READY orders can be retried after expiry.

Each order keeps its own lifecycle and stream. One rider ping refreshes both orders using their own pickup or destination. ETA measures direct travel to that order's target and excludes intervening stops. Customers never receive a companion order ID through tracking.

## Tracking and support

### Rider location

A location ping upserts one row per rider. Only active riders can write coordinates. A rider is offline at 60 seconds without a ping. The online check uses timestamps and requires no cleanup job.

### Event delivery

SSE sends an initial snapshot and observes committed assignment, status and location events. One writer shares a snapshot across viewers of an order and can combine rapid changes. Heartbeat comments every 15 seconds require no query. A disconnect removes that client. Terminal events hide coordinates and end the stream. Reconnect to obtain the latest snapshot. A slow client can delay the shared writer. Multiple web instances would need shared event delivery.

### Estimated arrival

The order can include a delivery destination. The database accepts either a complete coordinate pair or two nulls. The pair participates in idempotency checks. An assigned READY order targets the restaurant. PICKED_UP targets the customer's destination when supplied. Tracking and support share the same calculation.

```text
etaMinutes = ceil(60 × haversineDistanceKm / speedKmPerHour)
```

This ignores roads, traffic and preparation time. The last position can be stale. Orders without a destination have no delivery estimate after pickup.

### Support routing and data access

The selected provider receives the question and two tool definitions, `order_status` and `order_delay`. Cloudflare uses the OpenAI-compatible chat format and a server-side bearer token. Ollama uses its native chat format. The router accepts exactly one known function with an empty argument object. Plain model text, unknown tools, multiple calls, supplied IDs and unavailable AI all fall back to keyword routing.

The controller supplies the customer ID from the verified JWT. The selected lookup runs in a read-only transaction after inference and chooses the newest active order, falling back to the newest finished order. Java returns the factual result directly, suppressing stale estimates. No order rows, coordinates or JWTs are sent back to the model. The model cannot run SQL or mutate orders.

### Delay classification

Delay classifications use elapsed time since the last order update as a proxy for stage age. ACCEPTED beyond its threshold flags preparation. An unassigned READY order with a failed or overdue dispatch job flags assignment. Missing location yields insufficient evidence and stale location takes priority over delivery duration. A long pickup-to-delivery interval with fresh location flags delivery. These signals do not establish a root cause.
