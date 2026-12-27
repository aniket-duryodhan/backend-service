package com.example.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Bulk SMS file for the outreach vendor: a phone number, an opaque reference and the language to text in, nothing else.
 * Every run is a full replacement built from the golden records as they are now, so a consent change
 * shows up in the next pull.
 */
@RestController
@RequestMapping("/v1/exports/sms")
public class SmsExportController {

    private static final Logger log = LoggerFactory.getLogger(SmsExportController.class);

    /**
     * The first matching reason explains why a member is left out; no reason means the member may be texted.
     * SMS needs an explicit yes, and a number is dropped if anyone who opted out or died is listed on it.
     */
    private static final String ELIGIBILITY = """
            select g.member_id, g.phone, g.preferred_language, case
              when 'DECEASED' = any(block_reasons) then 'DECEASED'
              when 'DO_NOT_CONTACT' = any(block_reasons) then 'DO_NOT_CONTACT'
              when 'CONSENT_UNKNOWN' = any(block_reasons) then 'CONSENT_UNKNOWN'
              when 'ENROLLMENT_UNKNOWN' = any(block_reasons) then 'ENROLLMENT_UNKNOWN'
              when sms_ok is null then 'SMS_CONSENT_UNKNOWN'
              when not sms_ok then 'SMS_OPT_OUT'
              when phone is null then 'PHONE_UNUSABLE'
              when 'WRONG_NUMBER' = any(block_reasons) then 'WRONG_NUMBER'
              when exists (select 1 from golden_member o where o.tenant_id = g.tenant_id and o.phone = g.phone
                and o.block_reasons && array['DO_NOT_CONTACT', 'DECEASED']) then 'NUMBER_SHARED_WITH_BLOCKED_MEMBER'
              when gap_count = 0 then 'NO_OPEN_GAPS' end as reason
            from golden_member g where g.tenant_id = ? order by g.member_id""";

    private record Contact(String phone, String language) {}
    private record Row(UUID ref, String phone, String language) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final IngestService ingest;
    private final JsonMapper json;
    private final boolean enabled;

    public SmsExportController(JdbcTemplate jdbc, TransactionTemplate tx, IngestService ingest, JsonMapper json,
            @Value("${app.sms-export-enabled}") boolean enabled) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.ingest = ingest;
        this.json = json;
        this.enabled = enabled;
    }

    /** {"requested_by": "...", "dry_run": true} returns counts only. {"format": "csv"} returns the file itself. */
    @PostMapping
    ResponseEntity<?> export(@RequestAttribute(AccessFilter.TENANT) String tenant, @RequestAttribute(AccessFilter.ROLE) String role,
            @RequestBody JsonNode body) {
        if (!enabled) throw new ApiException(503, "SMS_EXPORT_DISABLED");
        String by = MemberController.required(body, "requested_by");
        // It is stored in the audit, so it must be a short name and not free text.
        if (!by.matches("[A-Za-z0-9._ -]{1,60}")) throw new ApiException(400, "REQUESTED_BY_INVALID");
        JsonNode dry = body.get("dry_run");
        if (dry != null && !dry.isBoolean()) throw new ApiException(400, "DRY_RUN_MUST_BE_TRUE_OR_FALSE");
        boolean dryRun = dry != null && dry.booleanValue();
        boolean csv = "csv".equals(MemberRow.text(body, "format"));

        return tx.execute(s -> {
            // Same lock as ingest, so no opt-out can land halfway through building the file.
            ingest.lock(tenant);
            Map<String, Contact> eligible = new LinkedHashMap<>();
            Map<String, Integer> excluded = new TreeMap<>();
            jdbc.query(ELIGIBILITY, rs -> {
                String reason = rs.getString("reason");
                if (reason == null) eligible.put(rs.getString("member_id"),
                        new Contact(rs.getString("phone"), language(rs.getString("preferred_language"))));
                else excluded.merge(reason, 1, Integer::sum);
            }, tenant);
            if (!dryRun) {
                jdbc.batchUpdate("insert into sms_export_ref (tenant_id, member_id, ref) values (?, ?, ?) on conflict do nothing",
                        eligible.keySet().stream().map(id -> new Object[] {tenant, id, UUID.randomUUID()}).toList());
            }
            List<Row> rows = new ArrayList<>();
            List<UUID> withdrawn = new ArrayList<>();
            // Withdrawn lists everyone ever sent who may not be texted now, so a missed pull loses nothing.
            jdbc.query("select member_id, ref from sms_export_ref where tenant_id = ? order by ref", rs -> {
                Contact c = eligible.get(rs.getString("member_id"));
                UUID ref = rs.getObject("ref", UUID.class);
                if (c == null) withdrawn.add(ref); else rows.add(new Row(ref, c.phone(), c.language()));
            }, tenant);

            UUID id = UUID.randomUUID();
            jdbc.update("""
                    insert into sms_export_run (id, tenant_id, requested_by, caller_role, dry_run, row_count, withdrawn_count, excluded, request_id)
                    values (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)""", id, tenant, by, role, dryRun, eligible.size(), withdrawn.size(),
                    json.writeValueAsString(excluded), MDC.get("request_id"));
            log.atInfo().addKeyValue("export_id", id).addKeyValue("dry_run", dryRun).addKeyValue("rows", eligible.size())
                    .addKeyValue("withdrawn", withdrawn.size()).log("sms_export_finished");

            if (csv && !dryRun) {
                StringBuilder file = new StringBuilder("ref,phone,language\n");
                rows.forEach(r -> file.append(r.ref()).append(',').append(r.phone()).append(',').append(r.language()).append('\n'));
                return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/csv"))
                        .header("Content-Disposition", "attachment; filename=\"sms-export.csv\"").header("X-Export-Id", id.toString())
                        .body((Object) file.toString());
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("export_id", id);
            out.put("dry_run", dryRun);
            out.put("row_count", eligible.size());
            out.put("withdrawn_count", withdrawn.size());
            // Why people were left out is our business, not the vendor's.
            if (!"vendor".equals(role)) {
                out.put("excluded", excluded);
                out.put("golden_records", eligible.size() + excluded.values().stream().mapToInt(Integer::intValue).sum());
            }
            if (!dryRun) {
                out.put("rows", rows);
                out.put("withdrawn", withdrawn);
            }
            return ResponseEntity.ok((Object) out);
        });
    }

    /** Source text, so only a plain language code may reach the file; anything else is left blank. */
    private static String language(String code) {
        return code != null && code.matches("[A-Za-z-]{2,10}") ? code : "";
    }

    /** Turns a reference the vendor sent back into our member ID. */
    @PostMapping("/match")
    Map<String, Object> match(@RequestAttribute(AccessFilter.TENANT) String tenant, @RequestBody JsonNode body) {
        UUID ref;
        try {
            ref = UUID.fromString(MemberController.required(body, "ref"));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "REF_INVALID");
        }
        var found = jdbc.queryForList("select member_id from sms_export_ref where tenant_id = ? and ref = ?", String.class, tenant, ref);
        if (found.isEmpty()) throw new ApiException(404, "REF_NOT_FOUND");
        return Map.of("member_id", found.get(0));
    }

    @GetMapping("/runs")
    List<Map<String, Object>> runs(@RequestAttribute(AccessFilter.TENANT) String tenant) {
        return jdbc.query("select * from sms_export_run where tenant_id = ? order by at desc limit 50", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("export_id", rs.getString("id"));
            m.put("at", IngestService.instant(rs, "at"));
            m.put("requested_by", rs.getString("requested_by"));
            m.put("caller_role", rs.getString("caller_role"));
            m.put("dry_run", rs.getBoolean("dry_run"));
            m.put("row_count", rs.getInt("row_count"));
            m.put("withdrawn_count", rs.getInt("withdrawn_count"));
            m.put("excluded", json.readTree(rs.getString("excluded")));
            m.put("request_id", rs.getString("request_id"));
            return m;
        }, tenant);
    }
}
