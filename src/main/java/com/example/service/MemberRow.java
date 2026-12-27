package com.example.service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

import tools.jackson.databind.JsonNode;

/**
 * One source row after cleaning. A field that is missing or unusable is null, so the merge skips it
 * and an older good value survives. Issues hold codes only, never values.
 */
public record MemberRow(String firstName, String lastName, String sex, Integer birthYear, String language,
        String phone, String careManager, String riskLevel, List<String> openGaps, String outcome,
        Boolean phoneOk, Boolean smsOk, Consent consent, String enrollmentStatus, Set<String> issues) {

    /** UNREADABLE means the source sent something that is not true or false. It blocks contact. */
    public enum Consent { OK, OPTED_OUT, UNREADABLE }

    static final List<String> RISK = List.of("Low", "Moderate", "High", "Very High");
    static final Set<String> GAPS = Set.of("CBP", "GSD", "COL-E");
    static final Set<String> STATUS = Set.of("active", "pending", "deceased");

    public static MemberRow parse(JsonNode n) {
        Set<String> issues = new TreeSet<>();
        String rawPhone = text(n, "phone");
        String phone = phone(rawPhone);
        if (phone == null) issues.add(rawPhone == null ? "PHONE_MISSING" : "PHONE_INVALID");

        String risk = text(n, "risk_level");
        if (risk != null) {
            String r = risk;
            risk = RISK.stream().filter(x -> x.equalsIgnoreCase(r)).findFirst().orElse(null);
            if (risk == null) issues.add("RISK_UNKNOWN");
        }
        String status = lower(text(n, "enrollment_status"));
        if (status != null && !STATUS.contains(status)) issues.add("ENROLLMENT_STATUS_UNKNOWN");

        List<String> gaps = null;
        JsonNode g = n.get("open_gaps");
        if (g != null && g.isArray()) {
            Set<String> set = new TreeSet<>();
            for (JsonNode code : g) {
                if (!code.isString() || code.stringValue().isBlank()) { issues.add("GAP_CODE_UNKNOWN"); continue; }
                String c = code.stringValue().trim().toUpperCase(Locale.ROOT);
                if (!GAPS.contains(c)) issues.add("GAP_CODE_UNKNOWN");
                set.add(c);
            }
            gaps = List.copyOf(set);
        } else if (g != null && !g.isNull()) {
            issues.add("OPEN_GAPS_INVALID");
        }

        JsonNode prefs = n.get("contact_prefs");
        Consent consent = null;
        if (prefs != null && !prefs.isNull()) {
            JsonNode d = prefs.isObject() ? prefs.get("do_not_contact") : prefs;
            if (d != null && !d.isNull()) {
                consent = !d.isBoolean() ? Consent.UNREADABLE : d.booleanValue() ? Consent.OPTED_OUT : Consent.OK;
            }
        }
        if (consent == Consent.UNREADABLE) issues.add("CONSENT_UNREADABLE");
        Boolean phoneOk = bool(prefs, "phone");
        if (consent == Consent.OPTED_OUT && Boolean.TRUE.equals(phoneOk)) issues.add("OPT_OUT_BUT_PHONE_ALLOWED");

        String outcome = lower(text(n, "last_contact_outcome"));
        if ("wrong_number".equals(outcome)) issues.add("LAST_CALL_WRONG_NUMBER");
        JsonNode by = n.get("birth_year");
        return new MemberRow(text(n, "first_name"), text(n, "last_name"), text(n, "sex"),
                by != null && by.isInt() ? by.intValue() : null, text(n, "preferred_language"), phone,
                text(n, "care_manager"), risk, gaps, outcome, phoneOk, bool(prefs, "sms"), consent, status, issues);
    }

    /** Contact time in UTC, or null with an issue code. A time without a zone is not guessed. */
    public static Instant eventTime(JsonNode n, Instant now, Set<String> issues) {
        String raw = text(n, "last_contact_at");
        if (raw == null) { issues.add("CONTACT_TIME_MISSING"); return null; }
        try {
            Instant at = OffsetDateTime.parse(raw).toInstant().truncatedTo(ChronoUnit.MICROS);
            // A future time would win every later merge, so it is not trusted for ordering.
            if (at.isAfter(now.plus(1, ChronoUnit.DAYS))) { issues.add("CONTACT_TIME_IN_FUTURE"); return null; }
            return at;
        } catch (DateTimeParseException e) {
            issues.add("CONTACT_TIME_INVALID");
            return null;
        }
    }

    /** Ten-digit North American number as +1XXXXXXXXXX, or null when it cannot be dialled. */
    static String phone(String raw) {
        if (raw == null || !raw.matches("[0-9()+.\\-\\s]+")) return null;
        String d = raw.replaceAll("\\D", "");
        if (d.length() == 11 && d.startsWith("1")) d = d.substring(1);
        return d.matches("[2-9]\\d{2}[2-9]\\d{6}") ? "+1" + d : null;
    }

    static String text(JsonNode n, String field) {
        JsonNode v = n == null ? null : n.get(field);
        if (v == null || !(v.isString() || v.isNumber())) return null;
        String s = v.asString().trim();
        return s.isEmpty() ? null : s;
    }

    private static Boolean bool(JsonNode n, String field) {
        JsonNode v = n == null || !n.isObject() ? null : n.get(field);
        return v != null && v.isBoolean() ? v.booleanValue() : null;
    }

    private static String lower(String s) { return s == null ? null : s.toLowerCase(Locale.ROOT); }
}
