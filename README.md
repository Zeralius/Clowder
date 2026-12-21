# Clowder

[![build](https://github.com/Zeralius/Clowder/actions/workflows/build.yml/badge.svg)](https://github.com/Zeralius/Clowder/actions/workflows/build.yml)

Route planning for a small delivery fleet. It turns one day's orders into routes that respect vehicle
capacity, customer time windows and shift lengths. A dispatcher publishes those routes, drivers
report back against them, and the application works out how late the day is running and which
customers it will miss.

![The demo: import 100 orders, plan 16 routes, publish one, let the driver report, see who will be missed](docs/demo.gif)

## The short version

| | |
| --- | --- |
| What it is | A REST backend in Java 21 with Spring Boot 4, PostgreSQL 17 and Flyway, and a route solver I wrote myself |
| How good the routes are | Scored on all 56 published Solomon instances: every order routed, 9 instances match the best-known distance exactly, and the totals are 9.6% above the best known. [Benchmarks](#benchmarks) |
| Correct under concurrency | A partial unique index allows one published plan per vehicle and day. A test publishes from [20 threads at once](#one-published-plan-per-vehicle-per-day) against a real PostgreSQL |
| Built for bad connections | Driver reports can arrive late, twice or out of order. [What actually happened](#what-actually-happened) |
| Security | Signed tokens that can still be revoked, three roles, ownership checks, rate-limited sign-in. [Who may do what](#who-may-do-what) |
| Tests | 185 unit tests and 162 integration tests on Testcontainers, including ArchUnit rules for the module boundaries. CI runs all of them |
| Where to start reading | [`RouteEvaluator`](src/main/java/dev/zeralius/clowder/planning/feasibility/RouteEvaluator.java) decides whether a route is allowed, [`HeuristicSolver`](src/main/java/dev/zeralius/clowder/planning/solver/HeuristicSolver.java) searches for one, and [`PlanPublisher`](src/main/java/dev/zeralius/clowder/planning/plan/domain/PlanPublisher.java) handles the publish race |

## Quick start

You need a JDK (21 or newer) and Docker. This works in PowerShell and in Bash:

```bash
java demo/Demo.java
```

It builds the application, starts it with an empty PostgreSQL on free ports, plays the day shown
above through the API and shuts everything down again. The route picture stays in
`target/demo/routes.svg`. The first build downloads the dependencies; after that the whole run takes
about half a minute.

### Step by step

The same day by hand, on ports 8080 and 5432, in one terminal. These are the Bash commands; the
[PowerShell version](#the-same-in-powershell) is below.

```bash
docker compose up -d --wait

# There is no default signing secret, and the application refuses to start without one.
export CLOWDER_JWT_SECRET=$(openssl rand -base64 48)
export CLOWDER_BOOTSTRAP_PASSWORD=$(openssl rand -hex 16)

./mvnw -DskipTests package
java -jar target/clowder-0.0.1-SNAPSHOT.jar > target/clowder.log 2>&1 &
curl -s --retry 60 --retry-delay 1 --retry-connrefused localhost:8080/actuator/health
```

On a database with no accounts the first start creates `admin` with that password. Leave
`CLOWDER_BOOTSTRAP_PASSWORD` unset and it generates one and prints it once in the log. If a port is
taken, set `CLOWDER_DB_PORT` or `SERVER_PORT` before you start.

```bash
# 1. Get a token. Everything below sends it as `Authorization: Bearer $TOKEN`.
TOKEN=$(curl -s -X POST localhost:8080/api/auth/token \
  -H 'Content-Type: application/json' \
  -d "{\"username\":\"admin\",\"password\":\"$CLOWDER_BOOTSTRAP_PASSWORD\"}" \
  | sed -E 's/.*"token":"([^"]+)".*/\1/')

# 2. Load 100 orders, 25 vehicles and a depot from a Solomon instance file. The file has no date,
#    so give it one in the future: step 9 compares the plan with the clock.
curl -X POST 'localhost:8080/api/import/solomon?serviceDate=2030-01-07' \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: text/plain' \
  --data-binary @benchmarks/solomon-100/In/RC101.txt

# 3. Plan that depot and day. Returns 202 with the run while a worker solves it.
curl -X POST localhost:8080/api/plan-runs \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"depotId":1,"serviceDate":"2030-01-07","budgetSeconds":5}'

#    Wait until it is no longer RUNNING. Then the run lists one draft plan per vehicle.
while curl -s localhost:8080/api/plan-runs/1 -H "Authorization: Bearer $TOKEN" | grep RUNNING; do sleep 1; done
curl localhost:8080/api/plan-runs/1 -H "Authorization: Bearer $TOKEN"

# 4. The same solve as a picture
curl -X POST localhost:8080/api/plan-runs/svg \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"depotId":1,"serviceDate":"2030-01-07","budgetSeconds":5}' > target/routes.svg

# 5. Read one of the draft plans, with the schedule for every stop
curl localhost:8080/api/plans/1 -H "Authorization: Bearer $TOKEN"

# 6. Publish it. This is the plan the driver gets, and it supersedes whatever was published
#    for that vehicle on that day.
curl -X POST localhost:8080/api/plans/1/publish -H "Authorization: Bearer $TOKEN"

# 7. Create a driver and roster them onto the plan. Until this happens no driver account can read
#    it or report against it.
curl -X POST localhost:8080/api/drivers \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"depotId":1,"employeeNo":"D-001","fullName":"Demo Driver","licenceClass":"B"}'

curl -X POST localhost:8080/api/plans/1/driver \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"driverId":1}'

# 8. Report what happened: out of the depot 25 minutes late, first delivery 20 minutes behind.
#    One key per event, sent again on every retry. Send the second one twice and it says replayed.
curl -X POST localhost:8080/api/plans/1/events \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"idempotencyKey":"demo-1","type":"DEPARTED_DEPOT","occurredAt":"2030-01-07T00:25:00Z"}'

curl -X POST localhost:8080/api/plans/1/events \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"idempotencyKey":"demo-2","planStopId":1,"type":"DELIVERED","occurredAt":"2030-01-07T01:32:00Z"}'

# 9. How far the day has drifted, and which windows are out of reach
curl localhost:8080/api/plans/1/tracking -H "Authorization: Bearer $TOKEN"
```

The ids are the ones an empty database hands out. To stop, and to start over with an empty database:

```bash
kill %1
docker compose down -v
```

Step 4 draws this: Solomon RC101, 100 customers, 16 routes, 1809.27 units.

<img src="docs/rc101-routes.svg" alt="RC101 solved into 16 routes" width="640">

### The same in PowerShell

<details>
<summary>Show the PowerShell commands</summary>

```powershell
docker compose up -d --wait

# There is no default signing secret, and the application refuses to start without one.
function New-Secret {
    $bytes = New-Object byte[] 48
    [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    [Convert]::ToBase64String($bytes)
}
$env:CLOWDER_JWT_SECRET = New-Secret
$env:CLOWDER_BOOTSTRAP_PASSWORD = New-Secret

.\mvnw.cmd -DskipTests package
$app = Start-Process java '-jar target/clowder-0.0.1-SNAPSHOT.jar' -PassThru -NoNewWindow -RedirectStandardOutput target/clowder.log
do {
    Start-Sleep 1
    $health = try { Invoke-RestMethod http://localhost:8080/actuator/health } catch { $null }
} until ($health.status -eq 'UP' -or $app.HasExited)
```

```powershell
$api = 'http://localhost:8080/api'
$day = '{"depotId":1,"serviceDate":"2030-01-07","budgetSeconds":5}'

# 1. Get a token
$login = @{ username = 'admin'; password = $env:CLOWDER_BOOTSTRAP_PASSWORD } | ConvertTo-Json
$token = (Invoke-RestMethod "$api/auth/token" -Method Post -ContentType application/json -Body $login).token
$call = @{ Headers = @{ Authorization = "Bearer $token" }; ContentType = 'application/json' }

# 2. Load 100 orders, 25 vehicles and a depot
Invoke-RestMethod "$api/import/solomon?serviceDate=2030-01-07" -Method Post -Headers $call.Headers -ContentType text/plain -InFile benchmarks/solomon-100/In/RC101.txt

# 3. Plan that day, wait for the worker and read the finished run
Invoke-RestMethod "$api/plan-runs" -Method Post @call -Body $day
while ((Invoke-RestMethod "$api/plan-runs/1" @call).status -eq 'RUNNING') { Start-Sleep 1 }
Invoke-RestMethod "$api/plan-runs/1" @call

# 4. The same solve as a picture
Invoke-RestMethod "$api/plan-runs/svg" -Method Post @call -Body $day -OutFile target/routes.svg

# 5. Read one of the draft plans
(Invoke-RestMethod "$api/plans/1" @call).stops | Format-Table reference, plannedArrival, plannedDeparture

# 6. Publish it
Invoke-RestMethod "$api/plans/1/publish" -Method Post @call

# 7. Create a driver and roster them onto the plan
Invoke-RestMethod "$api/drivers" -Method Post @call -Body '{"depotId":1,"employeeNo":"D-001","fullName":"Demo Driver","licenceClass":"B"}'
Invoke-RestMethod "$api/plans/1/driver" -Method Post @call -Body '{"driverId":1}'

# 8. Report what happened
Invoke-RestMethod "$api/plans/1/events" -Method Post @call -Body '{"idempotencyKey":"demo-1","type":"DEPARTED_DEPOT","occurredAt":"2030-01-07T00:25:00Z"}'
Invoke-RestMethod "$api/plans/1/events" -Method Post @call -Body '{"idempotencyKey":"demo-2","planStopId":1,"type":"DELIVERED","occurredAt":"2030-01-07T01:32:00Z"}'

# 9. How far the day has drifted, and which windows are out of reach
$tracking = Invoke-RestMethod "$api/plans/1/tracking" @call
$tracking
$tracking.projectedWindowMisses
```

To stop, and to start over with an empty database:

```powershell
Stop-Process $app
docker compose down -v
```

</details>

### What a plan run does

A plan run produces one draft plan per vehicle it used. Each stop carries the arrival, service start
and departure time the feasibility engine worked out, and the run itself lists any consignments no
vehicle could take. Publishing is a separate step, so a dispatcher sees what the solver proposed
before any driver does.

**The solve happens on a worker.** `POST /api/plan-runs` returns 202 as soon as the run row exists
and the caller polls `GET /api/plan-runs/{id}` until it is `SUCCEEDED` or `FAILED`. The resource was
written in that shape before there was a worker precisely so that the contract would not have to
change on the day there was one, and it did not. What the request thread still does is load the
problem, because an unknown depot, a closed one, or a depot with no active vehicles is a bad request
and deserves a 404 in the response to the request that made it rather than a `FAILED` run to discover
by polling. The pool is small, bounded and CPU-sized; when its queue is full the run is marked
`FAILED` with a reason, which is a worse answer than "solved" and a much better one than silence.

## The API

| Method | Path | What it does | Who |
| --- | --- | --- | --- |
| `POST` | `/api/auth/token` | Username and password in, bearer token out. Rate limited | anyone |
| `POST` | `/api/auth/sign-out` | Stops every token this caller holds, this one included | anyone signed in |
| `GET POST PUT DELETE` | `/api/users` | Account management. `DELETE` deactivates, `POST /{id}/sign-out` stops that account's tokens | admin |
| `GET POST PUT DELETE` | `/api/depots`, `/api/depots/{id}` | Depot CRUD. `DELETE` deactivates, `POST /{id}/reactivate` undoes it | admin writes, all read |
| `GET POST PUT DELETE` | `/api/vehicles` | Vehicle CRUD. `DELETE` deactivates | admin writes, all read |
| `GET POST PUT DELETE` | `/api/drivers` | Driver CRUD. `DELETE` deactivates | admin writes, all read |
| `GET POST` | `/api/consignments` | Create, and list by `serviceDate` with optional `depotId` | dispatcher |
| `POST` | `/api/consignments/{id}/transitions` | Move one consignment through its lifecycle | dispatcher |
| `POST` | `/api/import/solomon` | Import a raw Solomon instance file as `text/plain` | dispatcher |
| `POST` | `/api/plan-runs` | Solve a depot-day, store a draft plan per vehicle. 202 plus `Location` | dispatcher |
| `GET` | `/api/plan-runs/{id}` | One run: status, seed, solver version, plan ids, what it could not route | dispatcher |
| `POST` | `/api/plan-runs/svg` | The same solve, drawn as SVG | dispatcher |
| `GET` | `/api/plans/{id}` | One plan, with every stop and its planned times | its driver, or dispatcher |
| `GET` | `/api/plans?vehicleId=&serviceDate=` | Every version for a vehicle-day, newest first | filtered per driver |
| `POST` | `/api/plans/{id}/publish` | Publish a draft, superseding the version it replaces, under the caller name | dispatcher |
| `POST` | `/api/plans/{id}/driver` | Roster a driver onto a plan | dispatcher |
| `POST` | `/api/plans/{id}/events` | Record what a driver reported. Idempotent: a retry returns the original | its driver, or dispatcher |
| `GET` | `/api/plans/{id}/tracking` | Progress, current delay, and the windows the rest of the route can no longer meet | its driver, or dispatcher |

## Who may do what

Three roles. An admin owns reference data and accounts, a dispatcher plans and publishes, a driver
reports what happened. Everything is authenticated with a signed bearer token; there is no HTTP Basic
fallback, because a second authentication path to keep correct is a poor trade for being able to type
a password into curl.

**Two kinds of rule, enforced in two places, and that split is the interesting part.** Role rules are
about the URL, so they live in the filter chain: a driver posting to `/api/plan-runs` is refused
before any application code runs. The ownership rule is not about the URL — the plan id is in the
path and whose plan it is lives in the database — so it is enforced in the service that knows, and a
rule in the filter chain that looked like it covered that would be worse than no rule at all.

So: a driver may read and report against a plan rostered to them, and gets a 403 for anyone else's.
An unassigned plan belongs to no driver, so no driver may touch it. A dispatcher may report on any
plan, because entering events for a driver whose phone died in a basement car park is normal work
rather than a workaround. Reassigning a plan moves access with the roster. The version list is
filtered rather than refused, since a vehicle-day may hold versions that were someone else's before a
reassignment and a 403 for the whole list would be useless.

A few deliberate details. There is no default signing secret: unset it and the application refuses to
start and says why, because a shipped default is one anybody who read the source can forge with. The
token endpoint answers "invalid username or password" to a bad password, an unknown user and a
deactivated account alike, and hashes against a dummy hash when the user does not exist so that it
does not answer measurably faster for names that have no account. Passwords are bcrypt, hashing lives
with the encoder so no caller can store a plaintext by accident, and no response carries a password,
a hash, or a hint of either. An ArchUnit rule stops anything outside the security module touching
`SecurityContextHolder`, which is what keeps "who may do this?" in one place instead of spread across
every module that happens to care.

**The token endpoint is rate limited, and what it counts against is the decision worth reading.**
Two budgets, both counting failures only and both refusing before any bcrypt work is done, because
spending a hash on a request already over budget is the cost being avoided. Five failures for one
username *from one address*, twenty from one address across all usernames, in a sliding fifteen minute
window, answered with a 429 and a `Retry-After` measured from the oldest failure still counting.

The per-username budget is keyed on the caller address as well, and that is not an accident. A budget
keyed on the username alone means anyone who knows a dispatcher signs in here can take them off the
air for fifteen minutes by posting five wrong passwords: the lockout becomes the attack, and it costs
the attacker nothing. Keyed per address, a wrong guess from somewhere else cannot touch the real user,
while guessing from any one source is still capped. A successful sign-in clears that user's count and
deliberately does not refund the address budget, or an attacker holding one valid account could wipe
their own spray allowance whenever they liked.

What it does not do: one account guessed from many addresses at once is capped per address and not in
total, which needs a botnet and is bounded by the twelve-character password floor; the counters are in
memory, so two instances mean two budgets and twice the allowance; and nothing here limits requests in
general, which belongs at a reverse proxy rather than in the application. `X-Forwarded-For` is
ignored, because trusting a client-supplied header would make the address budget free to bypass — one
new value per request and every attempt looks like a new caller. Behind a proxy that overwrites it,
set `server.forward-headers-strategy`.

**The tokens are stateless and can still be revoked, which sounds like a contradiction and is
mostly a matter of what gets stored.** Each account carries one timestamp: a token is accepted only
if it was issued at or after it. Writing the current instant into that column therefore stops every
token the account is holding, in one update, with nothing to expire and nothing to clean up. Three
things write it — an admin calling `POST /api/users/{id}/sign-out` for a phone left in a cab, a
caller signing themselves out of every device, and any password change, because a password replaced
because it leaked must not leave the session it leaked into alive for another eight hours.
Deactivating an account does it too, so that reactivating later does not bring the leaver's old
token back with it.

The alternative is a deny list of individual token ids, which can revoke one token out of several.
It is not here, and the reason is that the operation this business has is "sign this account out
everywhere": nobody knows which of a user's tokens a thief is holding. A list would cost a row per
revocation and a job to delete the rows once the tokens they name had expired anyway, in exchange
for a precision there is no way to use.

What it does cost is one indexed read by username on every authenticated request, which also answers
whether the account is still active — so a deactivated account loses access on its next call rather
than when its token runs out. That read is paid rather than cached on purpose: a cache in front of
it would turn the one property the feature exists for into an eventually-true one. If it ever shows
up in a profile, the answer is a cache with a stated staleness bound written down here, not a quiet
one. The check sits in the JWT validator beside the expiry check, because "has this been revoked?"
is the same kind of question as "has this expired?" and the answer should come back the same way: a
401 from the resource server, saying no more about which of the two it was than the token endpoint
says about which half of a password was wrong.

All errors come back as RFC 9457 problem documents, so you always get `type`, `title`, `status` and
`detail`, plus a field-level `errors` list when validation fails. A 429 carries a `Retry-After`
header beside the document, because a 429 with no hint invites an immediate retry.

## How it fits together

```
fleet         depots, vehicles, drivers        |
consignment   orders, windows, state machine   | these cross a module boundary only through a
importer      Solomon instance files           | facade, by id, never by entity
planning
  model       flat problem: specs + matrix       no Spring, no JPA, no transaction
  feasibility RouteEvaluator: every violation    enforced by an ArchUnit rule
  solver      I1 construction, then local search
  render      SVG
  plan        the edge: entities to solver, stored plans, and the HTTP resources
execution     the driver event log, and plan against reality
security      accounts, tokens, and who may do what
```

Two rules hold most of this up.

**Entities never leave their module.** A consignment stores `depotId` as a plain `Long` rather than
a `@ManyToOne Depot`, so the consignment module can never walk into the fleet module's object graph.
An ArchUnit rule fails the build if anything tries.

**The planning core is plain Java.** The `model`, `feasibility`, `solver`, `bench` and `render`
packages are not allowed to import Spring, JPA or bean validation. That is why the solver can be
tested without starting a container, and why its whole test suite runs in well under a second. The
`planning.plan` package is deliberately left out of that rule, because translating between the two
worlds is exactly its job.

## One published plan per vehicle per day

A published plan is the document a driver works from, so two dispatchers must not be able to publish
conflicting plans for the same vehicle on the same day. You could enforce that with a `SELECT` and
then an `INSERT`, and it would be wrong: two dispatchers pressing publish in the same millisecond
both see nothing published and both write.

So the database enforces it instead.

```sql
create unique index uq_plan_published
  on plan (vehicle_id, service_date)
  where status = 'PUBLISHED';
```

Postgres indexes only the rows matching the predicate, so a vehicle-day may hold any number of
drafts and superseded versions while at most one published row can exist. The rule is structurally
impossible to break — not by a race, not by a bug in the service layer, not by an `UPDATE` typed into
psql at 2am. `PlanPublishConcurrencyIT` releases twenty threads through a latch at the same instant
and checks what is left: one published row, and one superseded row for every publish that got
through after the first. It runs on real Postgres through Testcontainers, because H2 has no partial
unique indexes and would pass for the wrong reason.

There are two locking mechanisms on `plan` and they solve different problems:

- the **partial unique index** stops two *different* plans both being published for one vehicle-day,
  which is a race between rows;
- **`@Version`** stops two dispatchers editing the *same* draft and one silently overwriting the
  other, which is a race on one row.

Publishing flushes twice rather than once. Hibernate may order the statements in a single flush as it
likes, and writing the new published row before the old one is superseded means two rows are briefly
published, which the index correctly refuses. Taking the old row out of the index first removes the
question.

A plan is also an artifact rather than a row that drifts: `publish()` only works on a draft,
`supersede()` only on a published plan, there is no status setter, and a published plan refuses new
stops. `plan_stop` stores the planned times, the reference and the address as a snapshot, so a
consignment edited next week does not quietly rewrite what was planned last week.

The most important design decision was separating *evaluating* a route from *searching* for one.
`RouteEvaluator` takes a route and reports every constraint it violates, and it is the independent
check. The solver has its own faster copy of that arithmetic for its inner loop, with a test that
asserts the two never disagree on randomly generated routes. Every route the solver returns is run
back through the evaluator before it is handed out, so an infeasible plan cannot escape.

## What actually happened

A plan is a forecast. Drivers report back against it, and they do it from phones with wrong clocks,
through tunnels, in bursts of six events at once.

In the [quick start](#step-by-step) the driver of plan 1 delivers the first of six stops 20 minutes
late. This is what `GET /api/plans/1/tracking` answers, with the list of stops left out:

```json
{
  "planId": 1,
  "stopsCompleted": 1,
  "stopsRemaining": 5,
  "currentDelayMinutes": 20,
  "lastKnownDeparture": "2030-01-07T01:32:00Z",
  "projectedWindowMisses": [
    {
      "consignmentId": 28,
      "reference": "RC101-028",
      "projectedArrival": "2030-01-07T01:52:00Z",
      "windowEnd": "2030-01-07T01:32:00Z",
      "lateByMinutes": 20
    }
  ]
}
```

Of the five customers left, one will be missed, and a dispatcher can call them now. The other four
windows still hold.

Four decisions carry this.

**Two timestamps, always.** `occurred_at` is the device clock and is used only for ordering;
`received_at` is the server clock and is what lateness and connectivity are reasoned about. A driver
who spent an hour in a basement car park uploads six events in one burst, and conflating the two
numbers makes that look like six things happening at once.

**Out-of-order arrival is accepted, not rejected.** A `DELIVERED` can land before its `ARRIVED`.
Rejecting means one dropped packet wedges a driver for the rest of the day, and buffering means
building a reconciliation system nobody asked for. So everything is accepted, sorted by device time,
and the fold is tolerant of gaps. That tolerance is deliberate rather than accidental: stop status
moves by precedence, not last-write-wins, so a late `ARRIVED` cannot downgrade a stop that is already
delivered.

**Replaying an event returns the original answer.** The client generates a key per event and retries
until something answers, so a retry is a successful call, not a 409 — the client cannot tell "you
told me already" from "thanks" and should not have to. The lookup is the behaviour and the unique
constraint is the backstop for two retries landing in the same millisecond.

**State is derived, and the stored copy has to prove it.** Stop status is a fold over the log, and
`plan_execution_state` and `plan_stop_state` hold the result so that tracking is a read rather than a
fold of the whole log on every call. That makes them a cache, and the only thing that makes a cache
acceptable here is being able to show it equals what it caches: the updater recomputes the whole
plan's projection and overwrites, rather than patching a delta, so it cannot drift by construction;
`rebuild` takes the same path deliberately; and `MaterialisedProjectionIT` checks the stored rows
against a fresh fold, repairs a cache it has deliberately corrupted, and confirms that tracking falls
back to folding when the stored rows are incomplete. The fold never went away, which is the point.

Recomputing a whole plan on every event is more work than applying one event's delta, and that is the
trade on purpose. A plan log is tens of events. An incremental fold would have to get every
out-of-order and duplicate case right a second time, somewhere else, with the precedence rules
duplicated — and the projector already does that, correctly, with tests.

The log itself is append-only: `DriverEvent` has no setters at all, which a test checks by reflection,
so there is no `UPDATE` for Hibernate to write.

**And what the driver reports moves the order, not just the event log.** Publishing a plan moves the
consignments on it to `PLANNED`, leaving the depot dispatches them, and a `DELIVERED` or `FAILED`
report moves that one consignment on. The marks are idempotent, they never drag a cancelled order
back out of a terminal state, and they walk an intermediate step rather than demanding it: a delivery
whose `DEPARTED_DEPOT` never arrived still means the parcel was delivered, and refusing it because
the paperwork is out of order would be absurd. Planned work stays plannable, which is what lets a
dispatcher replan a published day; dispatched work does not, because the driver is holding it.

And the projected misses are the reason M2 was built the way it was. They are not a new algorithm:
`DivergenceService` rebuilds a one-vehicle problem containing only the stops that are left, starting
from where the vehicle actually is and when it is actually running, and hands it to `RouteEvaluator`.
The `TimeWindowMissed` violations that come back *are* the report. The feasibility engine earning its
keep a second time is the strongest argument for having built it as a pure function with no framework
attached.

Where the vehicle is comes from the last completed stop, or the depot if nothing is done yet — never
from GPS. Device coordinates are stored but advisory, because geofenced auto-arrival is how a car
park turns into a delivery.

## Building and testing

```bash
./mvnw test     # 185 unit tests, no Docker needed
./mvnw verify   # the above plus 162 integration tests on Testcontainers, needs Docker
```

The name decides which plugin runs a test. A `*Test` class runs under Surefire and must not touch a
database. An `*IT` class runs under Failsafe and may.

`verify` also runs Spotless, so a badly formatted tree fails the build. `./mvnw spotless:apply`
fixes it. GitHub Actions runs exactly `./mvnw verify` on every push and pull request, which is why
that one command has to cover the formatter and the integration tests rather than just the fast
ones.

## Benchmarks

I score the solver against the published best-known solutions for Solomon's VRPTW benchmark set,
which is 56 instances of 100 customers each and has been the standard comparison for this problem
since 1987. The instance files are committed under `benchmarks/` so the numbers below can be
reproduced. See [`benchmarks/README.md`](benchmarks/README.md) for where they came from and how to
rebuild the table, and [`benchmarks/results.csv`](benchmarks/results.csv) for the per-instance
results.

All 56 instances, with a 5 second budget each. VRPTW papers report cumulative vehicles and
cumulative distance across the whole set, compared in that order, so this does the same:

| | mine | best-known | over by |
| --- | --- | --- | --- |
| Cumulative vehicles | 444 | 405 | +9.6% |
| Cumulative distance | 62650 | 57187 | +9.6% |
| Consignments left unrouted | 0 | 0 | |

| | |
| --- | --- |
| Matched best-known vehicle count | 28 of 56 instances |
| Matched best-known distance exactly | 9 instances |
| Mean per-instance distance gap | +10.1% (median +9.0%) |
| Solve time | 2 to 340 ms per instance, median 16 ms |

Broken down by family, where series 1 has tight time windows and series 2 has a long horizon:

| Family | C1 | C2 | R1 | R2 | RC1 | RC2 |
| --- | --- | --- | --- | --- | --- | --- |
| Mean distance gap | +3.7% | +13.7% | +8.2% | +14.2% | +7.9% | +12.8% |

What those numbers actually say:

- **Nine instances match the best-known distance exactly.** This is the result I trust most. You do
  not land on a published optimum by accident, so it means the distance arithmetic, the time window
  rules and the feasibility checks agree with the literature instead of just looking about right.
  C101 and a few others print a gap of `-0.00%`, which is floating point noise on an exact match and
  not an improvement on the best known.
- **Both numbers are about 10% over.** That is a normal place for an I1 construction with local
  search on top. Published state of the art sits at 0% by definition, and closing that gap needs
  search this does not do.
- **Series 2 is still worse than series 1.** A long horizon means long routes, and the
  first-improvement operators only get through part of a large neighbourhood before they converge.

Two of the solutions, as the application draws them. C101 on the left is one of the nine exact
matches: 10 routes, 828.94 units. R201 on the right is a weak one: 4 routes like the best known, but
21.7% more distance, and the crossing lines show where it goes.

<img src="docs/c101-routes.svg" alt="C101 solved into 10 routes, one per cluster" width="400"> <img src="docs/r201-routes.svg" alt="R201 solved into 4 long routes that cross each other" width="400">

### How the vehicle count got from 463 to 444

The first version used 463 vehicles. Two changes brought that down, and measuring before each one
mattered, because the obvious guess was wrong both times.

**Route elimination.** Relocate moves one stop at a time and accepts a move only if it shortens the
total or empties the source outright. Emptying a route of three stops needs three accepted moves,
and the first two empty nothing, so they get judged on distance alone and rejected. The route
survives and the vehicle stays out. A route elimination operator empties a whole route in one
all-or-nothing move instead: find a feasible home for every stop or change nothing. That took
vehicles to 445, at the cost of 1.3% more distance.

**Then the interesting measurement.** The obvious next step looked like an ejection chain, so that a
stop with nowhere to go could displace another one. Measuring first said no: after the search
converges, a typical route cannot rehouse four to nine of its stops, and only 4% of routes are
blocked by just one or two. The receiving routes were simply full. But full of what turned out to
matter: routes were running at 86% of their shift and only 65% of their weight capacity. Time was
binding, not load. A route that wastes shift time on a poor ordering cannot absorb anyone else's
stops, so vehicle count and distance were not really in tension. Better routes would give both.

**Iterated local search.** The search was converging in about 20 ms and leaving almost all of a 5
second budget unused, so there was somewhere obvious to spend it. After reaching a local optimum it
now pulls out 15% of the stops at random, reinserts them at their cheapest feasible positions, runs
the operators again, and keeps the result only if it beats the best seen. The randomness is seeded
from the config, so runs stay reproducible. That took vehicles to 444 and gave back all the distance
elimination had cost: against the first version, cumulative distance is now slightly lower rather
than higher, and across the 56 instances 28 came out better and none worse.

**What is left.** Raising the patience setting from 50 to 2000 so that the full budget gets used
changes nothing: still 444 vehicles, and 0.1% less distance for up to 5 seconds per instance. So the
limit now is the shape of the moves rather than the time available. Getting 444 nearer 405 needs a
neighbourhood that can rearrange several routes at once, which is what an ejection chain does, and
it needs it to work against time slack rather than spare capacity.

## Decisions worth knowing about

**Pagination is offset based** (`?page=&size=`, default 50). That is fine at the scale this targets,
since a depot-day is hundreds of rows rather than millions, but `OFFSET` gets progressively more
expensive on deep pages and can skip or repeat rows if the data changes between requests. Cursor
pagination would fix it and is not implemented.

**Distances are integers in a minor unit the provider defines**, millionths of a plane unit for
Solomon instances and whole metres for real geography. This way route totals add up exactly instead
of drifting in floating point.

**Travel times are rounded to whole minutes.** The published Solomon results use real-valued times,
so the gap column is comparing integer-time solutions against real-time best-knowns. The rounding
makes time windows slightly harder to satisfy rather than easier, so it cannot flatter these
results.

**Time windows are closed.** Starting service exactly at the window end counts as feasible, and
service is allowed to run past it. Standard VRPTW constrains when service *starts*, not when it
finishes. Arriving early and waiting is normal, not a violation.

**The objective is lexicographic:** fewest unrouted consignments first, then fewest vehicles, then
shortest distance. Swapping the last two around would make the numbers comparable to nothing.

**Solomon coordinates are plane units, not degrees.** They are stored raw, with x as longitude and y
as latitude. `LatLon` enforces a range of plus or minus 90 and 180, and the standard instances sit
inside roughly 0 to 100 on both axes, so an instance that would fall outside gets rejected with an
explanatory error instead of being silently clamped. Euclidean distance does not change when you
translate everything by a constant, so if that ever happens you can subtract a constant from every
coordinate and still match published results exactly. These instances have to be measured with
Euclidean distance and never haversine, because projecting them onto real geography would destroy
the comparison.

**Which geometry to measure in is a property of the depot, not a setting.** `depot.distance_model` is
`EUCLIDEAN` or `HAVERSINE`, the importer declares `EUCLIDEAN` explicitly for the reason above, and a
hand-created depot defaults to haversine because real geography is the normal case. The planner and
the divergence projection both read it from the depot, so they cannot disagree — which matters more
than it sounds, because if they did, every projected miss would be wrong by a conversion factor and
would still look plausible.

**Haversine travel time comes from the slowest active vehicle at the depot.** One distance matrix
serves every vehicle in a run, so travel time cannot be per-vehicle without a matrix per vehicle.
Taking the slowest is the pessimistic choice on purpose: a matrix that is optimistic about travel
time produces plans nobody can drive.

**The instance format carries no date**, so imports default to `2026-01-05` with the depot in UTC,
and travel time equals distance because the vehicle speed is nominal and unused.

## Status

The story is complete end to end: reference data in, a benchmark instance imported, a depot-day
solved on a worker, plans published as versioned artifacts with the publish rule enforced by the
database, the orders on them moved through their lifecycle by publishing and by what drivers report,
driver events ingested idempotently, plan against reality read from a materialised projection of
the event log, and every published version carrying the name of the account that published it.
Access is a signed bearer token that can nevertheless be taken back: deactivating an account, or
signing it out, stops the tokens it is already holding on their next request rather than when they
expire.

Not done yet, roughly in the order of how much they matter:

- **Divergence misses are computed per request.** The projection is materialised, but the projected
  window misses are not and cannot be: they depend on what time it is now. That is one evaluator run
  over the stops a driver has left, so it is small, but it is per call.
- **One distance matrix per run, so one average speed.** Travel time under haversine comes from the
  slowest active vehicle at the depot, because a matrix is shared by every vehicle in the run.
  Honouring a per-vehicle speed needs a matrix per vehicle, which is a real change rather than a
  tweak.
- **Travel time under haversine is a straight line at a fixed speed.** Real routing needs a routing
  engine; an OSRM provider behind a cache is the obvious next step and the interface already has the
  shape for it.
- **Pagination is offset based.** Fine at a depot-day of a few hundred rows, wrong at scale, and
  cursor pagination is not implemented.
- **The event log has no retention policy.** It only grows, and at some point a day that closed six
  months ago wants archiving rather than indexing.
- **Revocation is per account, not per token.** Signing out stops every token the account holds,
  because nothing records which token is which. Telling one device from another needs a token id in
  the claims and a row per revocation, and the operation anyone actually asks for — a lost phone —
  wants all of them anyway.
- **Every authenticated request reads the account row.** That is what makes revocation and
  deactivation immediate, and it is a read per request that a cache would make eventual. Fine at a
  dispatcher console and a few dozen phones; at a different scale it wants a cache with a staleness
  bound, or a short token lifetime and refresh tokens so that the read happens on refresh instead.
- **There are no refresh tokens.** Eight hours is a compromise between a session that outlives a
  revocation and a driver signing in during a shift. With refreshes the access token could live for
  minutes and the question would barely matter.
- **A token issued in the same second as a revocation is refused.** `iat` has one-second resolution,
  so a token minted inside that second cannot prove it came after the cutoff and is treated as
  though it did not. It costs whoever just signed themselves out one retried sign-in, and it is the
  safe side of the only error this comparison can make.
- **The login rate limit lives in memory, per instance.** Two instances mean two budgets and twice
  the allowance. Shared counters need shared state — Redis, a table, or doing it at the proxy — and
  an account guessed from many addresses at once is capped per address rather than in total.
- **Nothing limits requests in general.** The rate limit protects the token endpoint against password
  guessing and nothing else. A caller with a valid token can hammer any endpoint as fast as it will
  answer, which is a reverse proxy's job rather than the application's.

## Credits

The benchmark instances are Solomon's VRPTW problem set. Where they came from, and where the
best-known reference values are published, is recorded in
[`benchmarks/README.md`](benchmarks/README.md).
