package com.example.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import com.example.service.Merger.Claim;
import com.example.service.Merger.Event;
import com.example.service.Merger.Golden;
import tools.jackson.databind.json.JsonMapper;

class MergerTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final Instant NOW = Instant.parse("2026-12-20T12:00:00Z");
    static final String OK = "'contact_prefs':{'phone':true,'sms':false,'do_not_contact':false},'enrollment_status':'active'";
    static final String PHONE = "'phone':'(816) 555-0101'";

    static Event event(long seq, String fields) {
        var node = JSON.readTree(("{" + fields + "}").replace('\'', '"'));
        return new Event(seq, "h" + seq, MemberRow.eventTime(node, NOW, new TreeSet<>()),
                LocalDate.of(2026, 12, 14), MemberRow.parse(node));
    }

    static Golden merge(Event... events) {
        return Merger.merge("SYN-1", List.of(events), List.of(), Map.of(), Map.of());
    }

    @Test
    void latestInstantWinsEvenWhenItsTextSortsLower() {
        // 09:30-06:00 is 15:30Z, which is later than 14:00Z although the text sorts lower.
        Golden g = merge(event(1, "'risk_level':'High','last_contact_at':'2026-12-01T09:30:00-06:00'"),
                event(2, "'risk_level':'Low','last_contact_at':'2026-12-01T14:00:00Z'"));
        assertThat(g.riskLevel()).isEqualTo("High");
        assertThat(g.lastContactAt()).isEqualTo("2026-12-01T15:30:00Z");
    }

    @Test
    void everyArrivalOrderAndRepeatGivesTheSameRecord() {
        List<Event> events = new ArrayList<>(List.of(
                event(1, OK + "," + PHONE + ",'risk_level':'Low','last_contact_at':'2026-11-01T10:00:00Z'"),
                event(2, "'risk_level':'High','last_contact_at':'2026-12-01T10:00:00Z'"),
                event(3, "'risk_level':'Moderate','last_contact_at':'2026-12-01T10:00:00Z'"),
                event(4, "'risk_level':'Very High','last_contact_at':null"),
                event(5, "'care_manager':'A','last_contact_at':'not a time'")));
        Golden expected = merge(events.toArray(Event[]::new));
        assertThat(expected.riskLevel()).isEqualTo("Moderate"); // tie on time: higher hash
        for (int i = 0; i < 50; i++) {
            Collections.shuffle(events, new Random(i));
            assertThat(merge(events.toArray(Event[]::new))).isEqualTo(expected);
        }
    }

    @Test
    void nullOrBadPhoneInNewerRecordKeepsTheGoodOne() {
        for (String bad : List.of("null", "''", "'N/A'", "'000-000-0000'", "'5550100'", "'(816) 555-01'")) {
            Golden g = merge(event(1, OK + "," + PHONE + ",'last_contact_at':'2026-11-01T10:00:00Z'"),
                    event(2, "'phone':" + bad + ",'last_contact_at':'2026-12-01T10:00:00Z'"));
            assertThat(g.phone()).isEqualTo("+18165550101");
        }
    }

    @Test
    void optOutInAnOlderRecordStillBlocksUntilReviewed() {
        Event old = event(1, "'contact_prefs':{'do_not_contact':true},'last_contact_at':'2026-10-01T10:00:00Z'");
        Event recent = event(2, OK + "," + PHONE + ",'last_contact_at':'2026-12-01T10:00:00Z'");
        assertThat(merge(old, recent).blockReasons()).containsExactly(Merger.DNC);

        Golden reviewed = Merger.merge("SYN-1", List.of(old, recent), List.of(), Map.of(Merger.DNC, 2L), Map.of());
        assertThat(reviewed.callable()).isTrue();

        Event again = event(3, "'contact_prefs':{'do_not_contact':true},'last_contact_at':'2026-12-02T10:00:00Z'");
        assertThat(Merger.merge("SYN-1", List.of(old, recent, again), List.of(), Map.of(Merger.DNC, 2L), Map.of())
                .blockReasons()).contains(Merger.DNC);
    }

    @Test
    void deceasedIsSticky() {
        Golden g = merge(event(1, "'enrollment_status':'deceased','last_contact_at':null"),
                event(2, OK + "," + PHONE + ",'last_contact_at':'2026-12-01T10:00:00Z'"));
        assertThat(g.blockReasons()).containsExactly(Merger.DECEASED);
        assertThat(g.enrollmentStatus()).isEqualTo("deceased");
    }

    @Test
    void unknownOrUnreadableConsentBlocks() {
        assertThat(merge(event(1, PHONE + ",'enrollment_status':'active'")).blockReasons())
                .containsExactly("CONSENT_UNKNOWN");
        assertThat(merge(event(1, PHONE + ",'enrollment_status':'active','contact_prefs':{'do_not_contact':'no'}"))
                .blockReasons()).containsExactly("CONSENT_UNKNOWN");
    }

    @Test
    void wrongNumberBlocksThatNumberButNotACorrectedOne() {
        Event wrong = event(1, OK + "," + PHONE + ",'last_contact_outcome':'wrong_number','last_contact_at':'2026-11-01T10:00:00Z'");
        assertThat(merge(wrong).blockReasons()).containsExactly("WRONG_NUMBER");
        Event fixed = event(2, "'phone':'(816) 555-0199','last_contact_outcome':'voicemail','last_contact_at':'2026-12-01T10:00:00Z'");
        assertThat(merge(wrong, fixed).callable()).isTrue();
    }

    @Test
    void onlyAClosingClaimInTheMeasureYearClosesAGapAndOnlyOnce() {
        Event e = event(1, OK + "," + PHONE + ",'open_gaps':['CBP','GSD','CBP','COL-E']");
        Claim cbp = new Claim("CBP", LocalDate.of(2026, 12, 15), true);
        Claim lastYear = new Claim("GSD", LocalDate.of(2025, 12, 15), true);
        Claim info = new Claim("COL-E", LocalDate.of(2026, 12, 15), false);
        Golden g = Merger.merge("SYN-1", List.of(e), List.of(cbp, cbp, lastYear, info), Map.of(), Map.of());
        assertThat(g.openGaps()).containsExactly("COL-E", "GSD");
        assertThat(g.closedByClaim()).containsExactly("CBP");
    }

    @Test
    void timeWithoutZoneOrInTheFutureIsFlaggedNotTrusted() {
        var issues = new TreeSet<String>();
        assertThat(MemberRow.eventTime(JSON.readTree("{\"last_contact_at\":\"2026-12-01T10:00:00\"}"), NOW, issues)).isNull();
        assertThat(MemberRow.eventTime(JSON.readTree("{\"last_contact_at\":\"2030-01-01T10:00:00Z\"}"), NOW, issues)).isNull();
        assertThat(issues).containsExactly("CONTACT_TIME_INVALID", "CONTACT_TIME_IN_FUTURE");
    }

    @Test
    void coverSplitsAPanelAndIsStable() {
        var cover = Map.of("On Leave", List.of("A", "B"));
        assertThat(Merger.covered("SYN-1", "On Leave", cover)).isEqualTo(Merger.covered("SYN-1", "On Leave", cover)).isIn("A", "B");
        assertThat(Merger.covered("SYN-1", "Someone", cover)).isEqualTo("Someone");
    }
}
