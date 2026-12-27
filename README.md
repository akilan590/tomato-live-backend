# Tomato Live

Tomato Live is a Spring Boot API for food delivery. It coordinates payment verification, restaurant preparation, rider assignment and live tracking from checkout through delivery.

**Java 21** · **Spring Boot** · **Spring Security** · **Spring Data JPA** · **PostgreSQL**

[Local setup](#run-locally) · [Order walkthrough](#order-walkthrough) · [Tests](#tests) · [Deployment](#docker-and-render-with-neon) · [Architecture](ARCHITECTURE.md)

| Capability | Behavior |
| --- | --- |
| Order creation | Customer-scoped idempotency keys protect retries. The server calculates totals from submitted items. |
| Dispatch | Riders receive 30-second offers for one or two orders. Acceptance checks capacity under a database lock. |
| Live tracking | Server-Sent Events (SSE) deliver status, rider location and estimated arrival to authorized viewers. |
| Customer support | Two read-only lookups answer questions about progress and delays. Model routing is optional. |

## Run locally

Install JDK 21 and PostgreSQL. Create a database named `tomato_live` owned by your development user. The repository includes the Maven wrapper.

### Configure and start

From the project root in PowerShell 7, set the connection details and generate a local JWT key. Use an independent webhook secret.

```powershell
$env:DB_URL = 'jdbc:postgresql://localhost:5432/tomato_live'
$env:DB_USERNAME = Read-Host 'Database user'
$env:DB_PASSWORD = Read-Host 'Database password' -MaskInput
$env:JWT_SECRET = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
$env:PAYMENT_WEBHOOK_SECRET = Read-Host 'Webhook secret' -MaskInput
.\mvnw.cmd clean verify
java -jar target/tomato-live-0.0.1-SNAPSHOT.jar --spring.profiles.active=dev
```

On Unix use `./mvnw`. The dev profile lets Hibernate initialize development tables. Store deployment secrets outside Git and keep the JWT key stable across restarts.

### Verify access

- [Swagger UI](http://localhost:8080/docs) and [OpenAPI JSON](http://localhost:8080/api/docs) are public. Swagger uses same-origin requests. Paste the raw JWT into **Authorize**.
- `GET /health` checks process liveness without querying PostgreSQL. `GET /api/health` also requires authentication.
- `POST /api/auth/register` creates a customer with name, email and a password of at least 12 characters and at most 72 UTF-8 bytes. Login with email and password at `POST /api/auth/login`. Send `Authorization: Bearer <token>`. Tokens last one hour.

## Evaluation sandbox

> [!WARNING]
> Set `EVAL_ACTORS_ENABLED=true` before startup on an isolated evaluation database. The route is absent by default. When enabled, anyone reaching it can mint working test tokens and create persistent accounts. Restrict access at the deployment boundary where possible and disable it after evaluation. Never connect this mode to real customer data.

```http
POST /api/eval/actors
Content-Type: application/json

{"riders":5,"restaurants":2,"customers":3,"near":{"lat":13.0827,"lng":80.2707},"rider_capacity":2}
```

Each array contains an ID and token per actor. Riders also include capacity and start available with a location ping. Each count accepts 0–100, with at least one actor overall. Capacity accepts 1–100. Refresh rider locations within 60 seconds to stay eligible.

## Order walkthrough

Use the [Postman collections](postman/) with a separate token for each role.

1. As a customer, send `POST /api/orders` with a unique `Idempotency-Key` and `{"restaurantId":"<uuid>","items":[{"name":"Pizza","quantity":2,"price":150}]}`. Replaying the same payload returns the existing order. Reusing the key for different items returns 409.

2. Sign the exact JSON bytes of `{"id":"<unique-event-id>","type":"payment.succeeded","data":{"order_id":"<uuid>","amount":300}}`. Send to `POST /api/payments/webhook` with `X-Signature: t=<unix-seconds>,v1=<hex>`. Compute HMAC-SHA256 with the webhook secret over the ASCII timestamp, a period and the unmodified request body. The allowed clock difference is 300 seconds.

3. As the restaurant, send `{"status":"ACCEPTED"}` then `{"status":"READY"}` to `POST /api/orders/{id}/status`.

4. As the rider, use `GET /api/riders/me/offers` and `POST /api/riders/me/offers/{offerId}/accept` or `/reject`. Send `{"latitude":13.0827,"longitude":80.2707}` to `POST /api/riders/me/location`. The rider's own UUID also works in place of `me`. Use the status endpoint for PICKED_UP and DELIVERED.

5. Read `GET /api/orders/{id}` or subscribe with `curl.exe -N -H "Authorization: Bearer $token" "$baseUrl/api/orders/$id/track"`. The first tracking event is a snapshot. See [ETA limitations](ARCHITECTURE.md#tracking-and-support).

6. As the customer, send `{"question":"Why is my order late?"}` or `{"question":"Where is my order?"}` to `POST /api/support/ask`.

## Two-order dispatch

For an existing installation, apply [db/add-batch-offers.sql](db/add-batch-offers.sql) once before deploying this version. New databases use [db/init.sql](db/init.sql) alone.

To exercise batching, create a rider with two free slots. Create and pay for two orders with nearby restaurants and destinations, then mark both READY before the same worker poll. For a local demo, set `DISPATCH_POLL_MS=10000` to give yourself more time. Keep the rider online. Dispatch will send singles if there is no suitable partner or rider when a job runs.

Use the rider JWT with `GET /api/riders/me/offers`. Each entry keeps `order_id` for older clients. Use `order_ids` for the full trip in pickup and delivery order.

```json
{
  "offers": [{
    "offer_id": "09f8cb5f-8b14-43fb-b5d5-d09dcde56d59",
    "order_id": "ab49b458-3ec1-4810-a46b-60244abb9a62",
    "order_ids": ["ab49b458-3ec1-4810-a46b-60244abb9a62", "68c57b09-8bc5-4496-a448-aa3a84f39ae1"],
    "expires_at": "2026-12-27T09:30:30Z"
  }]
}
```

Send one bodyless POST to `/api/riders/me/offers/{offerId}/accept` or `/api/riders/me/offers/{offerId}/reject` within 30 seconds. The decision applies to every listed order. A successful acceptance leaves both READY. Report pickup and delivery separately for each order. See [route selection](ARCHITECTURE.md#two-order-trips).

## Delivery estimates

For a delivery ETA, include an optional `destination` in the original `POST /api/orders` request.

```json
{
  "restaurantId": "0334601c-f550-469e-abd4-f1e78ee02c83",
  "items": [{"name":"Pizza","quantity":2,"price":150}],
  "destination": {"latitude":13.12,"longitude":80.27}
}
```

Use the actual restaurant UUID. Both coordinates are required when a destination is supplied. Latitude must be within ±90 and longitude within ±180. Changing or omitting an existing destination on a retry with the same key returns 409.

For an assigned READY order, `etaDestination` is `RESTAURANT`. After pickup it switches to `CUSTOMER` if coordinates are available. Missing target or rider coordinates yield null ETA fields. Rider pings refresh the estimate. Tracking and support never return the customer's coordinates.

For an existing database created with the earlier schema, run [the one-time upgrade](db/add-delivery-destination.sql) before deploying. Fresh installations using the current [initializer](db/init.sql) already have these columns.

## Tests

The default Maven run skips database suites. Point the environment variables above at a **disposable test database**. Stop other application instances using it. Some tests commit fixtures and clean them up afterward.

```powershell
$env:RUN_DB_TESTS = 'true'
.\mvnw.cmd clean verify
```

[Postman collections](postman/) cover auth, orders and signed payments. For the order flow set `baseUrl` and `restaurantId`. The status collection also needs raw `customerToken`, `restaurantToken` and `PAYMENT_WEBHOOK_SECRET` in a private environment.

### Local concurrency and restart check

With Docker running and Node.js 22 or later installed, run from the repository root

```sh
docker build -t tomato-live:final .
node scripts/verify-runtime.mjs
```

This optional test creates its own Docker network, PostgreSQL 16 database, secrets and evaluation accounts. It exposes the 512 MB application container on a random loopback port. It kills only its own test application after two READY transactions, then starts a replacement with the same database. It checks replayed and distinct orders, dispatch recovery, capacity and competing offers. A second offer for one order is seeded directly in the disposable database to exercise the race. Twenty SSE clients connect, five disconnect and the remaining clients verify the latest position and final states after a burst of 500 pings. Containers and the network are removed on exit.

The timings include local HTTP and database work. They describe a short burst on the test machine. They cannot establish sustained production throughput or hosted availability.

## Docker and Render with Neon

The [Dockerfile](Dockerfile) selects the `prod` profile. Configure these values in the Render service environment and keep credentials out of Git.

| Required variable | Value |
| --- | --- |
| `DB_URL` | `jdbc:postgresql://<host>/<database>?sslmode=require` |
| `DB_USERNAME` | Neon database role |
| `DB_PASSWORD` | Password for that role |
| `JWT_SECRET` | Stable Base64-encoded signing key generated from 32 random bytes |
| `PAYMENT_WEBHOOK_SECRET` | Independent secret shared with the payment sender |

1. Create an empty PostgreSQL database. Run [db/init.sql](db/init.sql) **once** in the Neon SQL editor or via psql as the schema owner. The production profile validates the schema. Existing databases need reviewed migrations before schema changes.
2. Create a Render web service from the repository. Select Docker, use one instance and set the health check path to `/health`. Render supplies `PORT` (default locally: 8080).
3. Keep `EVAL_ACTORS_ENABLED=false` for public deployments. For a private [evaluation sandbox](#evaluation-sandbox), use the webhook secret supplied by the evaluator.
4. Deploy and check `/health`. Register and log in through `/docs` to verify database access. Run the order walkthrough with test accounts.

Free hosts can sleep, pausing dispatch and disconnecting streams. Monitor database usage and reconnect tracking clients after a restart.

## Configuration

| Optional setting | Default |
|---|---|
| `DISPATCH_RADIUS_KM` / `DISPATCH_POLL_MS` | 5 km / 1000 ms |
| `BATCH_MAX_SIZE` | 2. Set to 1 for single offers only |
| `BATCH_PICKUP_KM` / `BATCH_DELIVERY_KM` | 1 km between restaurants / 2 km between destinations |
| `BATCH_DETOUR_KM` | 0.5 km extra distance over separate deliveries |
| `DISPATCH_IDLE_CHECK` | PT30M in prod. PT0S keeps polling for multi-instance workers |
| `TRACKING_SPEED_KMH` | 25 |
| `OLLAMA_BASE_URL` / `OLLAMA_MODEL` / `OLLAMA_TIMEOUT` | http://127.0.0.1:11434 / qwen3.5:4b / PT15S |
| `SUPPORT_AI_PROVIDER` | ollama (default) or cloudflare |
| `CLOUDFLARE_ACCOUNT_ID` / `CLOUDFLARE_API_TOKEN` | Required only for Cloudflare Workers AI |
| `CLOUDFLARE_MODEL` | @cf/google/gemma-4-26b-a4b-it |
| `SUPPORT_PREPARATION` / `SUPPORT_ASSIGNMENT` | PT30M / PT5M |
| `SUPPORT_LOCATION_AGE` / `SUPPORT_DELIVERY` | PT60S / PT45M |

### Support AI on Render

Local development uses Ollama at `POST /api/chat`. An empty `OLLAMA_MODEL` disables model calls in Ollama mode.

For hosted inference without a laptop, set these values in Render's Environment tab and redeploy.

1. Set `SUPPORT_AI_PROVIDER` to `cloudflare`.
2. Set `CLOUDFLARE_ACCOUNT_ID` to your Cloudflare account's 32-character ID.
3. Store a Workers AI inference token for that account in `CLOUDFLARE_API_TOKEN`. Use the raw token without the Bearer prefix. Keep it out of Git and client requests.

The backend calls [Cloudflare Workers AI](https://developers.cloudflare.com/workers-ai/configuration/open-ai-compatibility/) directly. The provider receives the customer's question, including anything typed into it, plus fixed instructions and tool definitions. Java loads the actual order data using the authenticated identity. Both providers use the existing `OLLAMA_TIMEOUT` read timeout. Invalid responses, timeouts and [free quota](https://developers.cloudflare.com/workers-ai/platform/pricing/) errors fall back to keyword routing and the same database lookups.

After deployment, ask a support question and check Workers AI usage for a successful request. A factual reply alone can also come from the fallback.
