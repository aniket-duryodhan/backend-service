package com.example.service;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import tools.jackson.databind.JsonNode;

/** Ingest and operations. Everything under /v1 here needs an admin key. */
@RestController
public class AdminController {

    private static final int MAX_ROWS = 5000;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final IngestService ingest;
    private final PrometheusMeterRegistry prometheus;

    public AdminController(JdbcTemplate jdbc, TransactionTemplate tx, IngestService ingest, PrometheusMeterRegistry prometheus) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.ingest = ingest;
        this.prometheus = prometheus;
    }

    @GetMapping("/")
    Map<String, String> root() {
        return Map.of("service", "member-golden-records", "status", "ok", "admin", "/admin.html");
    }

    @GetMapping(value = "/metrics", produces = MediaType.TEXT_PLAIN_VALUE)
    String metrics() { return prometheus.scrape(); }

    /** Takes one export file exactly as the source API returns it. */
    @PostMapping("/v1/ingest/{source}")
    IngestService.Result ingest(@RequestAttribute(AccessFilter.TENANT) String tenant, @PathVariable("source") String source,
            @RequestBody JsonNode body) {
        if (!source.equals(IngestService.MEMBERS) && !source.equals(IngestService.CLAIMS)) throw new ApiException(404, "SOURCE_UNKNOWN");
        JsonNode data = body.get("data");
        if (data == null || !data.isArray()) throw new ApiException(400, "DATA_ARRAY_REQUIRED");
        if (data.size() > MAX_ROWS) throw new ApiException(413, "TOO_MANY_ROWS_IN_ONE_FILE");
        LocalDate snapshot = null;
        String raw = MemberRow.text(body, "snapshot_date");
        if (raw != null) {
            try {
                snapshot = LocalDate.parse(raw);
            } catch (DateTimeParseException e) {
                throw new ApiException(400, "SNAPSHOT_DATE_INVALID");
            }
        }
        List<JsonNode> rows = new ArrayList<>();
        data.forEach(rows::add);
        return ingest.ingest(tenant, source, snapshot, rows);
    }

    /** Counts and codes only, so this page can be shown to anyone who may see operations. */
    @GetMapping("/v1/status")
    Map<String, Object> status(@RequestAttribute(AccessFilter.TENANT) String t) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenant", t);
        out.put("totals", jdbc.queryForMap("""
                select (select count(*) from golden_member where tenant_id = ?) as members,
                  (select count(*) from member_event where tenant_id = ?) as member_events,
                  (select count(*) from claim_event where tenant_id = ?) as claims,
                  (select coalesce(sum(gap_count), 0) from golden_member where tenant_id = ?) as open_gaps,
                  (select coalesce(sum(cardinality(gaps_closed_by_claim)), 0) from golden_member where tenant_id = ?) as gaps_closed_by_claims,
                  (select count(*) from golden_member where tenant_id = ? and callable and gap_count > 0) as callable_with_gaps,
                  (select count(*) from dead_letter where tenant_id = ? and status = 'OPEN') as open_rejects""",
                t, t, t, t, t, t, t));
        out.put("blocked_by_reason", counts("select r, count(*) from golden_member, unnest(block_reasons) r where tenant_id = ? group by r order by r", t));
        out.put("data_issues", counts("select issue_code, count(*) from data_issue where tenant_id = ? group by 1 order by 1", t));
        out.put("rejects_by_reason", counts("select reason_code, count(*) from dead_letter where tenant_id = ? and status = 'OPEN' group by 1 order by 1", t));
        out.put("recent_runs", jdbc.queryForList("""
                select id, source, status, received, accepted, duplicates, rejected, members_changed, error_code, request_id, finished_at
                from ingest_run where tenant_id = ? order by finished_at desc limit 20""", t));
        return out;
    }

    @GetMapping("/v1/dead-letters")
    List<Map<String, Object>> deadLetters(@RequestAttribute(AccessFilter.TENANT) String tenant) {
        return jdbc.queryForList("""
                select id, source, row_index, reason_code, status, attempts, created_at, updated_at
                from dead_letter where tenant_id = ? order by created_at desc limit 200""", tenant);
    }

    @PostMapping("/v1/dead-letters/{id}/replay")
    Map<String, Object> replay(@RequestAttribute(AccessFilter.TENANT) String tenant, @PathVariable("id") UUID id,
            @RequestBody(required = false) JsonNode corrected) {
        var result = ingest.replay(tenant, id, corrected);
        if (result == null) throw new ApiException(404, "DEAD_LETTER_NOT_FOUND");
        return result;
    }

    /** Lifts a sticky flag. Refused while the newest source data still says the member is blocked. */
    @PostMapping("/v1/compliance-reviews")
    Map<String, Object> review(@RequestAttribute(AccessFilter.TENANT) String tenant, @RequestBody JsonNode body) {
        String member = MemberController.required(body, "member_id");
        String flag = MemberController.required(body, "flag");
        String reviewer = MemberController.required(body, "reviewer");
        String reason = MemberController.required(body, "reason");
        if (!flag.equals(Merger.DNC) && !flag.equals(Merger.DECEASED)) throw new ApiException(400, "FLAG_UNKNOWN");
        return tx.execute(s -> {
            ingest.lock(tenant);
            Long seq = jdbc.queryForObject("select max(seq) from member_event where tenant_id = ? and member_id = ?", Long.class, tenant, member);
            if (seq == null) throw new ApiException(404, "MEMBER_NOT_FOUND");
            String newest = flag.equals(Merger.DNC)
                    ? "select payload->'contact_prefs'->>'do_not_contact' = 'true' as blocked, payload->'contact_prefs'->>'do_not_contact' as v"
                    : "select lower(payload->>'enrollment_status') = 'deceased' as blocked, payload->>'enrollment_status' as v";
            var latest = jdbc.queryForList("select blocked from (" + newest + ", event_at, snapshot_date, content_hash"
                    + " from member_event where tenant_id = ? and member_id = ?) e where v is not null"
                    + " order by event_at desc nulls last, snapshot_date desc nulls last, content_hash desc limit 1", Boolean.class, tenant, member);
            if (!latest.isEmpty() && Boolean.TRUE.equals(latest.get(0))) throw new ApiException(409, "SOURCE_STILL_BLOCKED");
            jdbc.update("insert into compliance_review (tenant_id, member_id, flag, reviewer, reason, covers_seq) values (?,?,?,?,?,?)",
                    tenant, member, flag, reviewer, reason, seq);
            return Map.<String, Object>of("status", "RECORDED", "members_changed", ingest.rebuild(tenant, List.of(member), "compliance_review"));
        });
    }

    /** {"care_manager": "A", "cover_by": ["B", "C"]} splits A's panel. An empty list ends the cover. */
    @PutMapping("/v1/panel-cover")
    Map<String, Object> cover(@RequestAttribute(AccessFilter.TENANT) String tenant, @RequestBody JsonNode body) {
        String manager = MemberController.required(body, "care_manager");
        JsonNode by = body.get("cover_by");
        if (by == null || !by.isArray()) throw new ApiException(400, "COVER_BY_REQUIRED");
        List<String> names = new ArrayList<>();
        for (JsonNode n : by) {
            if (!n.isString() || n.stringValue().isBlank() || n.stringValue().equals(manager)) throw new ApiException(400, "COVER_BY_INVALID");
            names.add(n.stringValue().trim());
        }
        return tx.execute(s -> {
            ingest.lock(tenant);
            jdbc.update("delete from panel_cover where tenant_id = ? and care_manager = ?", tenant, manager);
            if (!names.isEmpty()) {
                jdbc.update("insert into panel_cover (tenant_id, care_manager, cover_by) values (?, ?, ?)", tenant, manager, names.toArray(String[]::new));
            }
            var ids = jdbc.queryForList("select member_id from golden_member where tenant_id = ? and feed_care_manager = ?", String.class, tenant, manager);
            return Map.<String, Object>of("members_moved", ingest.rebuild(tenant, ids, "panel_cover"));
        });
    }

    @PostMapping("/v1/members/audit")
    List<Map<String, Object>> audit(@RequestAttribute(AccessFilter.TENANT) String tenant, @RequestBody JsonNode body) {
        return jdbc.query("""
                select version, changed_fields, cause, request_id, at from merge_audit
                where tenant_id = ? and member_id = ? order by version""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("version", rs.getInt("version"));
            m.put("changed_fields", IngestService.list(rs, "changed_fields"));
            m.put("cause", rs.getString("cause"));
            m.put("request_id", rs.getString("request_id"));
            m.put("at", IngestService.instant(rs, "at"));
            return m;
        }, tenant, MemberController.required(body, "member_id"));
    }

    private Map<String, Object> counts(String sql, String tenant) {
        Map<String, Object> out = new LinkedHashMap<>();
        jdbc.query(sql, rs -> { out.put(rs.getString(1), rs.getLong(2)); }, tenant);
        return out;
    }
}
