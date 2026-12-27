# Member golden records

Takes Marigold Valley's member and claims exports, builds one trusted record per member for each tenant, and tells each care manager who to call next.

- **Live:** https://backend-service-4v2y.onrender.com (free plan: the first request after 15 idle minutes takes about a minute)
- **Status page:** [/admin.html](https://backend-service-4v2y.onrender.com/admin.html)
- **Scaling note:** [ARCHITECTURE.md](ARCHITECTURE.md)

## Run it

```bash
API_KEY=choose-a-key docker compose up --build    # http://localhost:8080
docker compose up -d db && mvn test              # tests use database service_test
```

Open `/admin.html`, enter the key, choose the export files and press **Load files**. Load them again and nothing changes.

## API

Send the key as `X-Api-Key`. The key decides the tenant. Member IDs and names go in request bodies, never in URLs.

| Call | Purpose |
|---|---|
| `POST /v1/ingest/members`, `POST /v1/ingest/claims` | Load one export file as the source API returns it (admin) |
| `POST /v1/members/lookup` `{"member_id"}` | One golden record |
| `POST /v1/members/search` `{"last_name","care_manager","risk_level","open_gap","block_reason","contactable","limit","after"}` | Search and page through a panel |
| `GET /v1/worklist?care_manager=&limit=` | Top N members to call, with the reason for each |
| `GET /v1/panel-summary?care_manager=` | Why the rest of the panel is not on the list |
| `POST /v1/outcomes` `{"member_id","outcome","occurred_at","do_not_contact"}` | Record a call result |
| `POST /v1/compliance-reviews` | Lift a do-not-contact or deceased flag, with reviewer and reason (admin) |
| `PUT /v1/panel-cover` `{"care_manager","cover_by":[]}` | Split a panel while someone is on leave (admin) |
| `GET /v1/dead-letters`, `POST /v1/dead-letters/{id}/replay` | Rejected rows (admin) |
| `POST /v1/members/audit`, `GET /v1/status` | Merge history, counts and runs (admin) |
| `GET /actuator/health/liveness`, `/actuator/health/readiness`, `/metrics` | Operations, no key |

## How it works

1. Each source row is stored once in `member_event`, keyed by tenant, member and content hash. A resend hits the same key.
2. The golden record is recomputed from all of a member's events, so file order and repeats cannot change it.
3. A record is written, versioned and audited only if a value really changed.

**Merge rules** (`Merger.java`)

- The latest `last_contact_at` wins, compared in UTC. Ties go to the newer export, then to the higher content hash.
- A missing, invalid or future time ranks oldest and is counted as an issue.
- Each field merges on its own. A null or unusable value never replaces a good one.
- `do_not_contact` and `deceased` are sticky: one report in any event blocks contact until a logged review.
- Unknown consent means no contact.
- Blocked members stay visible with reasons. Their phone number is withheld if they opted out, died, or have unknown consent.

**Call order:** most open gaps, then higher risk, then longest since last contact, with never-contacted members first. More gaps means one call can achieve more; risk splits the many ties. A member called in the last 7 days is skipped, otherwise the same people would lead the list every day.

**Choices**

- **Spring Boot and Java 17:** well-known tools with little to assemble.
- **Postgres:** unique keys give idempotency and one transaction covers a whole file. The worklist is a single partial index.
- **API keys:** hashed in memory, one tenant each, admin or reader role. Real users would need single sign-on.

## Assumptions

- `last_contact_at` is the event time, as agreed at kickoff. It dates the last call, not every field.
- A claim closes a gap only if it says `closes_gap`, its code matches, and its service date is in the measure year. The file has no payment status, so "paid" cannot be checked.
- `pending` enrolment does not block a call.
- A wrong-number result blocks that number, not a later corrected one.
- `COOLDOWN_DAYS` (7) is a guess to confirm with the care managers.

## Data issues found

112 members and 8 claims, checked by profiling every field before writing the parser. The status page counts the row-level ones.

| Issue | How it was found | Impact and handling |
|---|---|---|
| Contact times mix `Z`, `-05:00` and `-06:00` (22 rows have offsets) | Grouped time suffixes | Text order picks the wrong winner. All are converted to UTC. |
| 10 members opted out; 2 of them still have `phone: true` | Counted preference combinations | Reading only `phone` would call them. Opt-out wins. |
| 5 unusable phones: 7 digits, `N/A`, all zeros, cut short, empty | Checked against the North American format | Wasted calls. Not callable, and never replaces a good number. |
| 22 members' last call was a wrong number (2 also have an unusable phone) | Counted outcomes | They would lead the list and fail again. Kept off until corrected. |
| 26 members have no contact time | Counted nulls | They rank oldest in a merge, and first among equals on the worklist. |
| Files say 14 December, the brief says 20 December | Compared the header with the brief | Gaps look open that claims have since closed. `data_as_of` is the load time; the export date is stored. |
| 2 contacts are dated after the export date, both at exactly 06:00 UTC | Compared times with the header | Probably date-only values at midnight Central. Kept and flagged. |
| Only 4 of 8 claims close a gap; the rest are informational | Read `note` against open gaps | Counting them all would hide members who still need care. |
| 28 phone numbers are shared | Grouped by number | Phone cannot identify a member. Matching uses `member_id` only. |

There were no duplicate members, conflicting updates or deceased members in these files. Those rules are covered by tests.

## Tests

21 tests cover merge order (including 50 shuffles), repeat loads, stickiness and review, priority order, tenant separation, replay, and logs without member details. The API tests run on a real Postgres.

With 1 million invented members on a development machine and 5 parallel callers, p95 was 7 ms for lookup, 10 ms for search and 8 ms for the worklist. That is not a measurement of the free live host.

## Cut list

- Polling the source API every 15 minutes, with its rate limit. Files are pushed in instead.
- Checking that all pages of an export arrived.
- User sign-in, and encryption of name and phone columns.
- Compliance alerts and a schedule for deleting old events.
- Tests at 5 million members and on the live host.
- Yuki's compliance review, which must happen before go-live.
