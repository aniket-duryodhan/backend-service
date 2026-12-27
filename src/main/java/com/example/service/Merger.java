package com.example.service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.function.Function;

import com.example.service.MemberRow.Consent;

/**
 * Builds one golden record from everything known about a member. It is a pure function of the stored
 * events, so file order, repeats and late arrivals cannot change the answer.
 */
public final class Merger {

    public static final String DNC = "DO_NOT_CONTACT";
    public static final String DECEASED = "DECEASED";

    public record Event(long seq, String hash, Instant at, LocalDate snapshot, MemberRow row) {}
    public record Claim(String code, LocalDate serviceDate, boolean closesGap) {}

    public record Golden(String firstName, String lastName, String sex, Integer birthYear, String language,
            String phone, String phoneStatus, String feedCareManager, String careManager, String riskLevel,
            List<String> openGaps, List<String> closedByClaim, Instant lastContactAt, String outcome,
            Boolean phoneOk, Boolean smsOk, String enrollmentStatus, List<String> blockReasons, LocalDate snapshot) {
        public int riskRank() { return riskLevel == null ? 0 : MemberRow.RISK.indexOf(riskLevel) + 1; }
        public boolean callable() { return blockReasons.isEmpty(); }
    }

    /** Newest contact time first, then the newer export, then the higher content hash. No time ranks last. */
    static final Comparator<Event> NEWEST_FIRST = Comparator
            .comparing(Event::at, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(Event::snapshot, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(Event::hash).reversed();

    private Merger() {}

    /**
     * @param cleared flag name to the highest event seq a compliance reviewer has cleared
     * @param cover   care manager on leave to the people covering that panel
     */
    public static Golden merge(String memberId, Collection<Event> events, Collection<Claim> claims,
            Map<String, Long> cleared, Map<String, List<String>> cover) {
        List<Event> ev = events.stream().sorted(NEWEST_FIRST).toList();
        LocalDate snapshot = ev.stream().map(Event::snapshot).filter(Objects::nonNull)
                .max(Comparator.naturalOrder()).orElse(null);

        TreeSet<String> gaps = new TreeSet<>();
        List<String> known = first(ev, MemberRow::openGaps);
        if (known != null) gaps.addAll(known);
        TreeSet<String> closed = new TreeSet<>();
        for (Claim c : claims) {
            boolean inYear = snapshot == null || c.serviceDate().getYear() == snapshot.getYear();
            if (c.closesGap() && inYear && gaps.remove(c.code())) closed.add(c.code());
        }

        String phone = first(ev, MemberRow::phone);
        String phoneStatus = phone == null ? "UNUSABLE" : phoneStatus(ev, phone);
        Consent consent = first(ev, MemberRow::consent);
        Boolean phoneOk = first(ev, MemberRow::phoneOk);
        String status = first(ev, MemberRow::enrollmentStatus);

        // Sticky: one opt-out or death notice in any event holds until a logged review covers it.
        boolean dnc = sticky(ev, cleared.get(DNC), e -> e.row().consent() == Consent.OPTED_OUT);
        boolean deceased = sticky(ev, cleared.get(DECEASED), e -> "deceased".equals(e.row().enrollmentStatus()));

        List<String> block = new ArrayList<>();
        if (dnc) block.add(DNC);
        if (deceased) block.add(DECEASED);
        if (!dnc && (consent == null || consent == Consent.UNREADABLE)) block.add("CONSENT_UNKNOWN");
        if (!deceased && (status == null || !MemberRow.STATUS.contains(status))) block.add("ENROLLMENT_UNKNOWN");
        if (!dnc && Boolean.FALSE.equals(phoneOk)) block.add("PHONE_OPT_OUT");
        if (phone == null) block.add("PHONE_UNUSABLE");
        if ("WRONG_NUMBER".equals(phoneStatus)) block.add("WRONG_NUMBER");

        String feedManager = first(ev, MemberRow::careManager);
        return new Golden(first(ev, MemberRow::firstName), first(ev, MemberRow::lastName), first(ev, MemberRow::sex),
                first(ev, MemberRow::birthYear), first(ev, MemberRow::language), phone, phoneStatus, feedManager,
                covered(memberId, feedManager, cover), first(ev, MemberRow::riskLevel), List.copyOf(gaps),
                List.copyOf(closed), ev.isEmpty() ? null : ev.get(0).at(), first(ev, MemberRow::outcome), phoneOk,
                first(ev, MemberRow::smsOk), deceased ? "deceased" : status, List.copyOf(block), snapshot);
    }

    private static <T> T first(List<Event> newestFirst, Function<MemberRow, T> field) {
        for (Event e : newestFirst) {
            T v = field.apply(e.row());
            if (v != null) return v;
        }
        return null;
    }

    private static boolean sticky(List<Event> ev, Long clearedSeq, Function<Event, Boolean> flagged) {
        long through = clearedSeq == null ? -1 : clearedSeq;
        return ev.stream().anyMatch(e -> e.seq() > through && flagged.apply(e));
    }

    /** A wrong-number outcome counts against the number it was dialled on, not against a later correction. */
    private static String phoneStatus(List<Event> ev, String phone) {
        int source = 0;
        while (!phone.equals(ev.get(source).row().phone())) source++;
        for (int i = 0; i < ev.size(); i++) {
            MemberRow r = ev.get(i).row();
            boolean sameNumber = phone.equals(r.phone()) || (r.phone() == null && i < source);
            if (!sameNumber) continue;
            if ("reached".equals(r.outcome())) return "OK";
            if ("wrong_number".equals(r.outcome())) return "WRONG_NUMBER";
        }
        return "OK";
    }

    /** Splits a covered panel by member ID, so each member stays with the same cover. */
    static String covered(String memberId, String manager, Map<String, List<String>> cover) {
        List<String> by = manager == null ? null : cover.get(manager);
        return by == null || by.isEmpty() ? manager : by.get(Math.floorMod(memberId.hashCode(), by.size()));
    }
}
