package com.example.service;

import static com.example.service.IngestService.instant;
import static com.example.service.IngestService.list;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** What agents and care managers use. Member IDs and names travel in bodies, never in URLs. */
@RestController
@RequestMapping("/v1")
public class MemberController {

    private static final Set<String> OUTCOMES = Set.of("reached", "voicemail", "no_answer", "wrong_number");
    private static final int MAX_LIMIT = 200;

    private final JdbcTemplate jdbc;
    private final IngestService ingest;
    private final JsonMapper json;
    private final int cooldownDays;

    public MemberController(JdbcTemplate jdbc, IngestService ingest, JsonMapper json,
            @Value("${app.cooldown-days}") int cooldownDays) {
        this.jdbc = jdbc;
        this.ingest = ingest;
        this.json = json;
        this.cooldownDays = cooldownDays;
    }

    @PostMapping("/members/lookup")
    Map<String, Object> lookup(@RequestAttribute(AccessFilter.TENANT) String tenant, @RequestBody JsonNode body) {
        String id = required(body, "member_id");
        var found = jdbc.query("select * from golden_member where tenant_id = ? and member_id = ?",
                (rs, i) -> view(rs), tenant, id);
        if (found.isEmpty()) throw new ApiException(404, "MEMBER_NOT_FOUND");
        return Map.of("member", found.get(0), "data_as_of", asOf(tenant));
    }

    /** Blocked members are returned and flagged, so a care manager can see why nobody is calling. */
    @PostMapping("/members/search")
    Map<String, Object> search(@RequestAttribute(AccessFilter.TENANT) String tenant, @RequestBody JsonNode body) {
        StringBuilder sql = new StringBuilder("select * from golden_member where tenant_id = ?");
        List<Object> args = new ArrayList<>(List.of(tenant));
        String name = MemberRow.text(body, "last_name");
        if (name != null) {
            sql.append(" and lower(last_name) like ?");
            args.add(name.toLowerCase(Locale.ROOT).replaceAll("([%_\\\\])", "\\\\$1") + "%");
        }
        filter(body, "care_manager", " and care_manager = ?", sql, args);
        filter(body, "risk_level", " and risk_level = ?", sql, args);
        filter(body, "open_gap", " and ? = any(open_gaps)", sql, args);
        filter(body, "block_reason", " and ? = any(block_reasons)", sql, args);
        JsonNode contactable = body.get("contactable");
        if (contactable != null && contactable.isBoolean()) {
            sql.append(" and callable = ?");
            args.add(contactable.booleanValue());
        }
        if (args.size() == 1) throw new ApiException(400, "AT_LEAST_ONE_FILTER_REQUIRED");
        filter(body, "after", " and member_id > ?", sql, args);
        JsonNode l = body.get("limit");
        int limit = limit(l != null && l.isInt() ? l.intValue() : 25);
        sql.append(" order by member_id limit ?");
        args.add(limit);
        var members = jdbc.query(sql.toString(), (rs, i) -> view(rs), args.toArray());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("members", members);
        out.put("next_after", members.size() == limit ? members.get(limit - 1).get("member_id") : null);
        out.put("data_as_of", asOf(tenant));
        return out;
    }

    /**
     * Who to call next: most open gaps, then higher risk, then longest since last contact (never contacted
     * first), then member ID. Blocked members and anyone called in the last few days are left out.
     */
    @GetMapping("/worklist")
    Map<String, Object> worklist(@RequestAttribute(AccessFilter.TENANT) String tenant,
            @RequestParam("care_manager") String careManager, @RequestParam(value = "limit", defaultValue = "37") int limit) {
        List<Map<String, Object>> members = jdbc.query("""
                select * from golden_member
                where tenant_id = ? and care_manager = ? and callable and gap_count > 0
                  and (last_contact_at is null or last_contact_at < ?)
                order by gap_count desc, risk_rank desc, last_contact_at asc nulls first, member_id
                limit ?""", (rs, i) -> {
            Map<String, Object> m = view(rs);
            m.put("rank", i + 1);
            m.put("why", rs.getInt("gap_count") + " open gap(s), " + rs.getString("risk_level") + " risk, "
                    + (instant(rs, "last_contact_at") == null ? "never contacted" : "last contact "
                            + ChronoUnit.DAYS.between(instant(rs, "last_contact_at"), Instant.now()) + " day(s) ago"));
            return m;
        }, tenant, careManager, Timestamp.from(Instant.now().minus(cooldownDays, ChronoUnit.DAYS)), limit(limit));
        return Map.of("care_manager", careManager, "members", members, "data_as_of", asOf(tenant));
    }

    /** Why members on a panel are not on the worklist. A member with two reasons counts under both. */
    @GetMapping("/panel-summary")
    Map<String, Object> summary(@RequestAttribute(AccessFilter.TENANT) String tenant,
            @RequestParam("care_manager") String careManager) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("care_manager", careManager);
        out.putAll(jdbc.queryForMap("""
                select count(*) as members, count(*) filter (where callable and gap_count > 0) as callable_with_gaps,
                  count(*) filter (where gap_count = 0) as no_open_gaps from golden_member
                where tenant_id = ? and care_manager = ?""", tenant, careManager));
        Map<String, Object> reasons = new LinkedHashMap<>();
        jdbc.query("""
                select r, count(*) from golden_member, unnest(block_reasons) r
                where tenant_id = ? and care_manager = ? group by r order by r""",
                rs -> { reasons.put(rs.getString(1), rs.getLong(2)); }, tenant, careManager);
        out.put("blocked_by_reason", reasons);
        out.put("data_as_of", asOf(tenant));
        return out;
    }

    /** A call result is one more event, so it goes through the same merge and the same duplicate check. */
    @PostMapping("/outcomes")
    IngestService.Result outcome(@RequestAttribute(AccessFilter.TENANT) String tenant, @RequestBody JsonNode body) {
        String id = required(body, "member_id");
        String outcome = required(body, "outcome").toLowerCase(Locale.ROOT);
        if (!OUTCOMES.contains(outcome)) throw new ApiException(400, "OUTCOME_UNKNOWN");
        Instant at;
        try {
            at = OffsetDateTime.parse(required(body, "occurred_at")).toInstant();
        } catch (DateTimeParseException e) {
            throw new ApiException(400, "OCCURRED_AT_NEEDS_DATE_TIME_AND_ZONE");
        }
        if (at.isAfter(Instant.now().plus(5, ChronoUnit.MINUTES))) throw new ApiException(400, "OCCURRED_AT_IN_FUTURE");
        Integer known = jdbc.queryForObject("select count(*) from golden_member where tenant_id = ? and member_id = ?",
                Integer.class, tenant, id);
        if (known == null || known == 0) throw new ApiException(404, "MEMBER_NOT_FOUND");
        var event = json.createObjectNode().put("member_id", id).put("last_contact_at", at.toString())
                .put("last_contact_outcome", outcome);
        JsonNode optOut = body.get("do_not_contact");
        if (optOut != null && !optOut.isNull()) {
            // Turning the flag off needs a logged compliance review, so only true is accepted here.
            if (!optOut.isBoolean() || !optOut.booleanValue()) throw new ApiException(400, "OPT_OUT_CAN_ONLY_BE_SET_HERE");
            event.putObject("contact_prefs").put("do_not_contact", true);
        }
        return ingest.ingest(tenant, IngestService.OUTCOME, null, List.of(event));
    }

    static Map<String, Object> view(ResultSet rs) throws SQLException {
        List<String> block = list(rs, "block_reasons");
        boolean mustNotContact = block.contains(Merger.DNC) || block.contains(Merger.DECEASED) || block.contains("CONSENT_UNKNOWN");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("member_id", rs.getString("member_id"));
        m.put("first_name", rs.getString("first_name"));
        m.put("last_name", rs.getString("last_name"));
        m.put("birth_year", rs.getObject("birth_year"));
        m.put("preferred_language", rs.getString("preferred_language"));
        m.put("contactable", rs.getBoolean("callable"));
        m.put("block_reasons", block);
        // Withheld, not just flagged, so a screen that ignores the flag still cannot start a call.
        m.put("phone", mustNotContact ? null : rs.getString("phone"));
        m.put("phone_status", rs.getString("phone_status"));
        m.put("sms_allowed", !mustNotContact && Boolean.TRUE.equals(rs.getObject("sms_ok")));
        m.put("care_manager", rs.getString("care_manager"));
        m.put("risk_level", rs.getString("risk_level"));
        m.put("open_gaps", list(rs, "open_gaps"));
        m.put("gaps_closed_by_claim", list(rs, "gaps_closed_by_claim"));
        m.put("last_contact_at", instant(rs, "last_contact_at"));
        m.put("last_contact_outcome", rs.getString("last_contact_outcome"));
        m.put("enrollment_status", rs.getString("enrollment_status"));
        m.put("version", rs.getInt("version"));
        m.put("updated_at", instant(rs, "updated_at"));
        return m;
    }

    private Object asOf(String tenant) {
        var t = jdbc.query("select finished_at from ingest_run where tenant_id = ? and status = 'OK' order by finished_at desc limit 1",
                (rs, i) -> instant(rs, "finished_at"), tenant);
        return t.isEmpty() ? "never" : t.get(0);
    }

    static String required(JsonNode body, String field) {
        String v = MemberRow.text(body, field);
        if (v == null) throw new ApiException(400, field.toUpperCase(Locale.ROOT) + "_REQUIRED");
        return v;
    }

    private static void filter(JsonNode body, String field, String clause, StringBuilder sql, List<Object> args) {
        String v = MemberRow.text(body, field);
        if (v != null) { sql.append(clause); args.add(v); }
    }

    private static int limit(int n) {
        if (n < 1 || n > MAX_LIMIT) throw new ApiException(400, "LIMIT_MUST_BE_1_TO_200");
        return n;
    }
}
