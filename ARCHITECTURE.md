# Scaling to 5 million members per tenant

**Flow.** The API stores each export page in object storage, puts a small message on a queue, and replies at once. Workers read pages, store events, and rebuild the affected members. Messages carry a file reference, never member data.

**Queue and ordering.** Partition by tenant and member ID, so one worker owns a member. This replaces today's per-tenant lock, which allows one writer at a time. Order across partitions does not matter, because the merge gives the same answer in any order.

**Backpressure.** Workers take a limited number of messages. If queue age passes five minutes, polling slows down. Reads keep serving the last good data and show its age.

**Retries and dead letters.** Temporary faults retry five times with growing, randomised delays. Bad rows go straight to the dead-letter table, because retrying cannot fix them. Replay is safe: content hashes make repeats harmless.

**Connection pool.** Start near `cores × 2` active connections for the whole database, so about 16 on 8 cores. Four workers with 3 each and two API instances with 2 each use exactly that. Reads get their own pool so a large load cannot starve them. Add PgBouncer as instances grow.

**Database work.** Load with `COPY` into a staging table and merge in sets, not row by row. Partition events by tenant and month. Compact old events only after keeping their sticky flags.

**What Postgres gives up.** Writes go through one primary, so extra write capacity means bigger hardware or splitting tenants. Name search is prefix only. Replicas lag, so consent checks must read the primary. In return we get transactions, unique keys and one system to run.
