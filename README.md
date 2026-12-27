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

### Try the live service

The key `demo-invented-data-only` opens a separate tenant that holds only the invented files in [`samples/`](samples). They include a time-zone conflict, a repeated row, an older opt-out, a death notice and two bad rows.

```bash
URL=https://backend-service-4v2y.onrender.com; KEY='X-Api-Key: demo-invented-data-only'; JSON='Content-Type: application/json'
curl -H "$KEY" -H "$JSON" --data @samples/members_1.json $URL/v1/ingest/members
curl -H "$KEY" -H "$JSON" --data @samples/members_2.json $URL/v1/ingest/members
curl -H "$KEY" -H "$JSON" --data @samples/claims.json $URL/v1/ingest/claims
curl -H "$KEY" "$URL/v1/worklist?care_manager=Demo%20A&limit=5"
curl -H "$KEY" -H "$JSON" --data '{"member_id":"DEMO-004"}' $URL/v1/members/lookup   # blocked, phone withheld
```

The Marigold Valley data sits under a private key, which is shared with the reviewers and is not in this repository.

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
| `POST /v1/exports/sms` `{"requested_by","dry_run","format"}` | SMS file for the outreach vendor (admin or vendor key) |
| `POST /v1/exports/sms/match` `{"ref"}`, `GET /v1/exports/sms/runs` | Turn a vendor reference into a member ID; who ran each export (admin) |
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

## SMS export

`POST /v1/exports/sms` returns `ref`, `phone` and `language` for each member who may be texted, and nothing else. `"format": "csv"` returns a file. `"dry_run": true` returns counts only.

- **Who is in:** members with an open gap, a usable number and `sms: true`. A missing SMS preference counts as no: Andre said it is not an opt-out and left this choice to us. No member in the current exports has one missing.
- **Who is never in:** anyone who opted out or died, and any number that also belongs to such a member. 28 numbers in the exports are shared, so checking members alone would still text some opted-out people. Each run reports how many were dropped for this.
- **Fields:** Yuki in compliance signed off phone, an opaque reference and preferred language, as relayed by Andre. Language lets the vendor text in Spanish.
- **Reference:** a random ID that stays the same for a member. The vendor never sees our member ID; `/match` turns a reference back into one.
- **Running it again:** each run is a full replacement built from current records, under the same lock as ingest. `withdrawn` lists every reference sent before that may not be texted now. The vendor must replace its old file and stop texting withdrawn references. The CSV has no withdrawn list.
- **Totals:** members who said no to SMS are counted apart from opt-outs and deaths. Rows plus all excluded counts equal `golden_records`.
- **Audit:** each run stores who asked, when, how many rows, and why others were left out.
- **Vendor access:** `VENDOR_KEYS=marigold-valley:some-key` gives a key that opens only this call.
- **Roll back:** set `SMS_EXPORT_ENABLED=false`. The two new tables can stay; nothing else uses them.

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

28 tests cover merge order (including 50 shuffles), repeat loads, stickiness and review, priority order, tenant separation, replay, the SMS export, and logs without member details. The API tests run on a real Postgres.

With 1 million invented members on a development machine and 5 parallel callers, p95 was 7 ms for lookup, 10 ms for search and 8 ms for the worklist. That is not a measurement of the free live host.

## Cut list

- Polling the source API every 15 minutes, with its rate limit. Files are pushed in instead.
- Checking that all pages of an export arrived.
- User sign-in, and encryption of name and phone columns.
- Sending the SMS file to the vendor, encrypting it, and streaming very large ones.
- Compliance alerts and a schedule for deleting old events.
- Tests at 5 million members and on the live host.
- Yuki's compliance review, which must happen before go-live.

## AI use

Claude (Opus 5.6, in Claude Code) profiled the data and wrote the code, tests, README and scaling note. It also proposed the call order, the 7-day gap between calls, and keeping wrong numbers off the list. Aniket accepted the proposals.

**An AI error that was rejected:** Claude's first access check read the request path in a way that was empty in the test server, so requests skipped the API-key check. They failed with a 400 and returned no data. The API tests exposed it, and the check now reads the full path. Requests without a valid key are tested to return 401.

**Done by Aniket personally:** entered the database password and started the first deployment, created the service's API key, agreed the call order, and downloaded the export files.
