package com.example.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.service.Merger.Claim;
import com.example.service.Merger.Event;
import com.example.service.Merger.Golden;
import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Stores source rows once, then rebuilds the golden record of each member they touch. */
@Service
public class IngestService {

    public static final String MEMBERS = "members";
    public static final String CLAIMS = "claims";
    public static final String OUTCOME = "outcome";

    private static final Logger log = LoggerFactory.getLogger(IngestService.class);
    private static final int REBUILD_CHUNK = 500;

    public record Result(UUID runId, String status, int received, int accepted, int duplicates, int rejected,
            int membersChanged) {}

    private static final class Counts { int accepted, duplicates, rejected, changed; }

    /** A row that cannot be used. The code is safe to log; the row itself goes to the dead letters. */
    private static final class Rejected extends Exception {
        final String code;
        Rejected(String code) { super(code, null, false, false); this.code = code; }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final MeterRegistry metrics;

    public IngestService(JdbcTemplate jdbc, TransactionTemplate tx, JsonMapper json, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.json = json;
        this.metrics = metrics;
    }

    /** One file is one transaction: it lands whole or not at all, and a retry is safe. */
    public Result ingest(String tenant, String source, LocalDate snapshot, List<JsonNode> rows) {
        UUID run = UUID.randomUUID();
        Instant started = Instant.now();
        Result result;
        try {
            result = tx.execute(s -> {
                lock(tenant);
                Counts c = new Counts();
                Set<String> touched = new LinkedHashSet<>();
                for (int i = 0; i < rows.size(); i++) store(tenant, source, snapshot, rows.get(i), i, run, c, touched);
                c.changed = rebuild(tenant, touched, source);
                recordRun(run, tenant, source, "OK", rows.size(), c, null, started);
                return new Result(run, "OK", rows.size(), c.accepted, c.duplicates, c.rejected, c.changed);
            });
        } catch (RuntimeException e) {
            // Everything rolled back, so readers keep the last good data. Only the failure is recorded.
            recordRun(run, tenant, source, "FAILED", rows.size(), new Counts(), e.getClass().getSimpleName(), started);
            throw e;
        }
        metrics.counter("ingest_rows_total", "source", source, "result", "accepted").increment(result.accepted());
        metrics.counter("ingest_rows_total", "source", source, "result", "duplicate").increment(result.duplicates());
        metrics.counter("ingest_rows_total", "source", source, "result", "rejected").increment(result.rejected());
        log.atInfo().addKeyValue("run_id", run).addKeyValue("source", source)
                .addKeyValue("received", rows.size()).addKeyValue("accepted", result.accepted())
                .addKeyValue("duplicates", result.duplicates()).addKeyValue("rejected", result.rejected())
                .addKeyValue("members_changed", result.membersChanged()).log("ingest_finished");
        return result;
    }

    /** Tries a dead letter again, as it was or with a corrected row. */
    public Map<String, Object> replay(String tenant, UUID id, JsonNode corrected) {
        return tx.execute(s -> {
            lock(tenant);
            var found = jdbc.queryForList("""
                    select source, payload::text as payload, row_index, snapshot_date, status from dead_letter
                    where tenant_id = ? and id = ?""", tenant, id);
            if (found.isEmpty()) return null;
            var d = found.get(0);
            if ("RESOLVED".equals(d.get("status"))) return Map.of("id", id, "status", "RESOLVED", "note", "already resolved");
            JsonNode row = corrected != null ? corrected : json.readTree(Objects.toString(d.get("payload"), "null"));
            String source = (String) d.get("source");
            LocalDate snapshot = d.get("snapshot_date") == null ? null : ((java.sql.Date) d.get("snapshot_date")).toLocalDate();
            UUID run = UUID.randomUUID();
            Set<String> touched = new LinkedHashSet<>();
            try {
                boolean isNew = accept(tenant, source, snapshot, row, run, touched);
                rebuild(tenant, touched, "replay");
                jdbc.update("update dead_letter set status = 'RESOLVED', attempts = attempts + 1, updated_at = now() where id = ?", id);
                return Map.of("id", id, "status", "RESOLVED", "duplicate", !isNew);
            } catch (Rejected e) {
                jdbc.update("update dead_letter set reason_code = ?, attempts = attempts + 1, updated_at = now() where id = ?", e.code, id);
                return Map.of("id", id, "status", "OPEN", "reason_code", e.code);
            }
        });
    }

    /** Writers for one tenant take turns, so two overlapping files cannot merge from a half-seen history. */
    void lock(String tenant) {
        jdbc.query("select pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> {}, tenant);
    }

    private void store(String tenant, String source, LocalDate snapshot, JsonNode row, int index, UUID run,
            Counts c, Set<String> touched) {
        try {
            if (accept(tenant, source, snapshot, row, run, touched)) c.accepted++; else c.duplicates++;
        } catch (Rejected e) {
            c.rejected++;
            String body = canonical(row);
            jdbc.update("""
                    insert into dead_letter (id, tenant_id, source, content_hash, row_index, reason_code, payload, snapshot_date)
                    values (?, ?, ?, ?, ?, ?, ?::jsonb, ?) on conflict (tenant_id, source, content_hash)
                    do update set attempts = dead_letter.attempts + 1, updated_at = now()""",
                    UUID.randomUUID(), tenant, source, sha256(body), index, e.code,
                    "INVALID_CHARACTERS".equals(e.code) ? null : body, snapshot);
        }
    }

    /** @return true if the row is new, false if exactly this content was stored before */
    private boolean accept(String tenant, String source, LocalDate snapshot, JsonNode row, UUID run,
            Set<String> touched) throws Rejected {
        if (row == null || !row.isObject()) throw new Rejected("ROW_NOT_AN_OBJECT");
        String body = canonical(row);
        if (body.contains("\\u0000")) throw new Rejected("INVALID_CHARACTERS");
        String id = MemberRow.text(row, "member_id");
        if (id == null) throw new Rejected("MEMBER_ID_MISSING");
        if (!id.matches("[A-Za-z0-9-]{1,64}")) throw new Rejected("MEMBER_ID_INVALID");
        touched.add(id);
        return CLAIMS.equals(source) ? acceptClaim(tenant, id, row, sha256(body), run)
                : acceptMember(tenant, id, source, snapshot, row, body, run);
    }

    private boolean acceptMember(String tenant, String id, String source, LocalDate snapshot, JsonNode row,
            String body, UUID run) {
        String hash = sha256(body);
        MemberRow parsed = MemberRow.parse(row);
        Set<String> issues = new TreeSet<>(parsed.issues());
        Instant at = MemberRow.eventTime(row, Instant.now(), issues);
        if (at != null && snapshot != null && at.isAfter(snapshot.plusDays(2).atStartOfDay().toInstant(ZoneOffset.UTC))) {
            issues.add("CONTACT_AFTER_SNAPSHOT_DATE");
        }
        // A resend only moves the snapshot date forward, which keeps the tie-break independent of arrival order.
        boolean isNew = Boolean.TRUE.equals(jdbc.queryForObject("""
                insert into member_event (tenant_id, member_id, content_hash, event_at, snapshot_date, payload, run_id)
                values (?, ?, ?, ?, ?, ?::jsonb, ?) on conflict (tenant_id, member_id, content_hash)
                do update set snapshot_date = greatest(member_event.snapshot_date, excluded.snapshot_date)
                returning (xmax = 0)""", Boolean.class,
                tenant, id, hash, at == null ? null : Timestamp.from(at), snapshot, body, run));
        if (isNew && MEMBERS.equals(source)) {
            for (String issue : issues) {
                jdbc.update("insert into data_issue values (?, ?, ?, ?) on conflict do nothing", tenant, id, hash, issue);
            }
        }
        return isNew;
    }

    private boolean acceptClaim(String tenant, String id, JsonNode row, String hash, UUID run) throws Rejected {
        String code = MemberRow.text(row, "code");
        if (code == null) throw new Rejected("CLAIM_CODE_MISSING");
        LocalDate service = date(row, "service_date", "SERVICE_DATE_INVALID");
        if (service == null) throw new Rejected("SERVICE_DATE_MISSING");
        LocalDate received = date(row, "received_date", "RECEIVED_DATE_INVALID");
        if (received != null && service.isAfter(received)) throw new Rejected("SERVICE_AFTER_RECEIVED");
        if (service.isAfter(LocalDate.now(ZoneOffset.UTC).plusDays(1))) throw new Rejected("SERVICE_DATE_IN_FUTURE");
        return jdbc.update("""
                insert into claim_event (tenant_id, member_id, content_hash, code, service_date, received_date, closes_gap, run_id)
                values (?, ?, ?, ?, ?, ?, ?, ?) on conflict do nothing""",
                tenant, id, hash, code.toUpperCase(java.util.Locale.ROOT), service, received,
                "closes_gap".equals(MemberRow.text(row, "note")), run) == 1;
    }

    private static LocalDate date(JsonNode row, String field, String code) throws Rejected {
        String raw = MemberRow.text(row, field);
        if (raw == null) return null;
        try {
            return LocalDate.parse(raw);
        } catch (DateTimeParseException e) {
            throw new Rejected(code);
        }
    }

    /** Recomputes golden records from the full history. Writes, versions and audits only real changes. */
    int rebuild(String tenant, Collection<String> memberIds, String cause) {
        List<String> all = List.copyOf(memberIds);
        int changed = 0;
        Map<String, List<String>> cover = new HashMap<>();
        jdbc.query("select care_manager, cover_by from panel_cover where tenant_id = ?",
                rs -> { cover.put(rs.getString(1), list(rs, "cover_by")); }, tenant);
        for (int i = 0; i < all.size(); i += REBUILD_CHUNK) {
            changed += rebuildChunk(tenant, all.subList(i, Math.min(all.size(), i + REBUILD_CHUNK)), cover, cause);
        }
        return changed;
    }

    private int rebuildChunk(String tenant, List<String> ids, Map<String, List<String>> cover, String cause) {
        String[] arr = ids.toArray(String[]::new);
        Map<String, List<Event>> events = new HashMap<>();
        jdbc.query("""
                select seq, member_id, content_hash, event_at, snapshot_date, payload::text as payload
                from member_event where tenant_id = ? and member_id = any(?)""", rs -> {
            events.computeIfAbsent(rs.getString("member_id"), k -> new ArrayList<>()).add(new Event(rs.getLong("seq"),
                    rs.getString("content_hash"), instant(rs, "event_at"), rs.getObject("snapshot_date", LocalDate.class),
                    MemberRow.parse(json.readTree(rs.getString("payload")))));
        }, tenant, arr);
        Map<String, List<Claim>> claims = new HashMap<>();
        jdbc.query("select member_id, code, service_date, closes_gap from claim_event where tenant_id = ? and member_id = any(?)",
                rs -> { claims.computeIfAbsent(rs.getString(1), k -> new ArrayList<>())
                        .add(new Claim(rs.getString(2), rs.getObject(3, LocalDate.class), rs.getBoolean(4))); }, tenant, arr);
        Map<String, Map<String, Long>> cleared = new HashMap<>();
        jdbc.query("""
                select member_id, flag, max(covers_seq) from compliance_review
                where tenant_id = ? and member_id = any(?) group by 1, 2""",
                rs -> { cleared.computeIfAbsent(rs.getString(1), k -> new HashMap<>()).put(rs.getString(2), rs.getLong(3)); },
                tenant, arr);
        Map<String, Map.Entry<Golden, Integer>> current = new HashMap<>();
        jdbc.query("select * from golden_member where tenant_id = ? and member_id = any(?)",
                rs -> { current.put(rs.getString("member_id"), Map.entry(golden(rs), rs.getInt("version"))); }, tenant, arr);

        int changed = 0;
        for (var e : events.entrySet()) {
            String id = e.getKey();
            Golden next = Merger.merge(id, e.getValue(), claims.getOrDefault(id, List.of()),
                    cleared.getOrDefault(id, Map.of()), cover);
            var before = current.get(id);
            List<String> fields = changedFields(before == null ? null : before.getKey(), next);
            if (fields.isEmpty()) continue;
            int version = before == null ? 1 : before.getValue() + 1;
            write(tenant, id, next, version);
            // Field names only: the audit says what changed and why, never the values.
            jdbc.update("""
                    insert into merge_audit (tenant_id, member_id, version, changed_fields, cause, request_id)
                    values (?, ?, ?, ?, ?, ?)""", tenant, id, version, fields.toArray(String[]::new), cause, MDC.get("request_id"));
            changed++;
        }
        return changed;
    }

    private void write(String tenant, String id, Golden g, int version) {
        jdbc.update("""
                insert into golden_member (tenant_id, member_id, first_name, last_name, sex, birth_year, preferred_language,
                  phone, phone_status, feed_care_manager, care_manager, risk_level, risk_rank, open_gaps, gap_count,
                  gaps_closed_by_claim, last_contact_at, last_contact_outcome, phone_ok, sms_ok, enrollment_status,
                  block_reasons, callable, snapshot_date, version, updated_at)
                values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,now())
                on conflict (tenant_id, member_id) do update set
                  first_name = excluded.first_name, last_name = excluded.last_name, sex = excluded.sex,
                  birth_year = excluded.birth_year, preferred_language = excluded.preferred_language,
                  phone = excluded.phone, phone_status = excluded.phone_status,
                  feed_care_manager = excluded.feed_care_manager, care_manager = excluded.care_manager,
                  risk_level = excluded.risk_level, risk_rank = excluded.risk_rank, open_gaps = excluded.open_gaps,
                  gap_count = excluded.gap_count, gaps_closed_by_claim = excluded.gaps_closed_by_claim,
                  last_contact_at = excluded.last_contact_at, last_contact_outcome = excluded.last_contact_outcome,
                  phone_ok = excluded.phone_ok, sms_ok = excluded.sms_ok, enrollment_status = excluded.enrollment_status,
                  block_reasons = excluded.block_reasons, callable = excluded.callable,
                  snapshot_date = excluded.snapshot_date, version = excluded.version, updated_at = now()""",
                tenant, id, g.firstName(), g.lastName(), g.sex(), g.birthYear(), g.language(), g.phone(), g.phoneStatus(),
                g.feedCareManager(), g.careManager(), g.riskLevel(), g.riskRank(), g.openGaps().toArray(String[]::new),
                g.openGaps().size(), g.closedByClaim().toArray(String[]::new),
                g.lastContactAt() == null ? null : Timestamp.from(g.lastContactAt()), g.outcome(), g.phoneOk(), g.smsOk(),
                g.enrollmentStatus(), g.blockReasons().toArray(String[]::new), g.callable(), g.snapshot(), version);
    }

    static Golden golden(ResultSet rs) throws SQLException {
        return new Golden(rs.getString("first_name"), rs.getString("last_name"), rs.getString("sex"),
                rs.getObject("birth_year", Integer.class), rs.getString("preferred_language"), rs.getString("phone"),
                rs.getString("phone_status"), rs.getString("feed_care_manager"), rs.getString("care_manager"),
                rs.getString("risk_level"), list(rs, "open_gaps"), list(rs, "gaps_closed_by_claim"),
                instant(rs, "last_contact_at"), rs.getString("last_contact_outcome"),
                rs.getObject("phone_ok", Boolean.class), rs.getObject("sms_ok", Boolean.class),
                rs.getString("enrollment_status"), list(rs, "block_reasons"), rs.getObject("snapshot_date", LocalDate.class));
    }

    private static List<String> changedFields(Golden before, Golden after) {
        if (before == null) return List.of("created");
        List<String> out = new ArrayList<>();
        for (var c : Golden.class.getRecordComponents()) {
            try {
                if (!Objects.equals(c.getAccessor().invoke(before), c.getAccessor().invoke(after))) out.add(c.getName());
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
        // A newer snapshot of unchanged facts is not a change to the member.
        return out.equals(List.of("snapshot")) ? List.of() : out;
    }

    private void recordRun(UUID run, String tenant, String source, String status, int received, Counts c, String error, Instant started) {
        jdbc.update("""
                insert into ingest_run (id, tenant_id, source, status, received, accepted, duplicates, rejected,
                  members_changed, error_code, request_id, started_at, finished_at) values (?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                run, tenant, source, status, received, c.accepted, c.duplicates, c.rejected, c.changed, error,
                MDC.get("request_id"), Timestamp.from(started), Timestamp.from(Instant.now()));
    }

    static Instant instant(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    static List<String> list(ResultSet rs, String col) throws SQLException {
        Array a = rs.getArray(col);
        return a == null ? List.of() : Arrays.asList((String[]) a.getArray());
    }

    /** Same content gives the same text whatever order its keys arrive in. */
    String canonical(JsonNode n) { return json.writeValueAsString(sorted(n)); }

    private Object sorted(JsonNode n) {
        if (n == null) return null;
        if (n instanceof ObjectNode o) {
            Map<String, Object> m = new TreeMap<>();
            o.properties().forEach(p -> m.put(p.getKey(), sorted(p.getValue())));
            return new LinkedHashMap<>(m);
        }
        if (n.isArray()) {
            List<Object> l = new ArrayList<>();
            n.forEach(x -> l.add(sorted(x)));
            return l;
        }
        return n;
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
