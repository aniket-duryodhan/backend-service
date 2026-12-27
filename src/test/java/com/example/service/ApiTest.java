package com.example.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Runs against a real Postgres. Every member here is invented. */
@SpringBootTest(properties = {"app.tenant=t1", "app.api-key=admin-key-1", "app.api-keys=t2:admin-key-2", "app.reader-keys=t1:reader-key-1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class ApiTest {

    record Reply(int status, JsonNode body) {}

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;

    @BeforeEach
    void clean() {
        jdbc.execute("truncate ingest_run, member_event, claim_event, data_issue, golden_member, merge_audit, dead_letter, compliance_review, panel_cover");
    }

    Reply send(MockHttpServletRequestBuilder req, String key, String body) throws Exception {
        if (key != null) req.header("X-Api-Key", key);
        if (body != null) req.contentType("application/json").content(body.replace('\'', '"'));
        var res = mvc.perform(req).andReturn().getResponse();
        String text = res.getContentAsString();
        return new Reply(res.getStatus(), text.startsWith("{") || text.startsWith("[") ? json.readTree(text) : null);
    }

    Reply post1(String path, String body) throws Exception { return send(post(path), "admin-key-1", body); }

    static String member(String id, String gaps, String risk, String at, String extra) {
        return "{'member_id':'" + id + "','first_name':'Zelda','last_name':'Quillfeather','phone':'(816) 555-0101','care_manager':'Cm A',"
                + "'risk_level':'" + risk + "','open_gaps':[" + gaps + "],'last_contact_at':" + (at == null ? "null" : "'" + at + "'")
                + ",'contact_prefs':{'phone':true,'sms':false,'do_not_contact':false},'enrollment_status':'active'" + extra + "}";
    }

    static String file(String... rows) { return "{'snapshot_date':'2026-12-14','data':[" + String.join(",", rows) + "]}"; }

    List<String> worklist(int limit) throws Exception {
        var r = send(get("/v1/worklist").param("care_manager", "Cm A").param("limit", "" + limit), "reader-key-1", null);
        return r.body().get("members").valueStream().map(m -> m.get("member_id").stringValue()).toList();
    }

    String golden() {
        return jdbc.queryForList("select to_jsonb(g)::text from golden_member g order by member_id", String.class).toString();
    }

    @Test
    void ingestingTheSameFilesAgainChangesNothing() throws Exception {
        String members = file(member("SYN-1", "'CBP','GSD'", "High", "2026-11-01T10:00:00Z", ""), member("SYN-2", "'CBP'", "Low", null, ""), "{'first_name':'NoId'}");
        String claims = "{'data':[{'member_id':'SYN-1','code':'CBP','service_date':'2026-12-15','received_date':'2026-12-17','note':'closes_gap'}]}";
        var first = post1("/v1/ingest/members", members).body();
        assertThat(first.get("accepted").intValue()).isEqualTo(2);
        assertThat(first.get("rejected").intValue()).isEqualTo(1);
        post1("/v1/ingest/claims", claims);
        String before = golden();
        JsonNode totals = post1Status().get("totals");
        assertThat(totals.get("open_gaps").intValue()).isEqualTo(2);
        assertThat(totals.get("gaps_closed_by_claims").intValue()).isEqualTo(1);

        for (int i = 0; i < 3; i++) {
            var again = post1("/v1/ingest/members", members).body();
            assertThat(again.get("accepted").intValue()).isZero();
            assertThat(again.get("members_changed").intValue()).isZero();
            assertThat(post1("/v1/ingest/claims", claims).body().get("accepted").intValue()).isZero();
        }
        assertThat(golden()).isEqualTo(before); // same values, versions and update times
        assertThat(post1Status().get("totals")).isEqualTo(totals);
    }

    JsonNode post1Status() throws Exception { return send(get("/v1/status"), "admin-key-1", null).body(); }

    @Test
    void lateOldFileDoesNotOverwriteANewerOne() throws Exception {
        post1("/v1/ingest/members", file(member("SYN-1", "'CBP'", "High", "2026-12-01T10:00:00Z", "")));
        post1("/v1/ingest/members", file(member("SYN-1", "'CBP','GSD'", "Low", "2026-11-01T10:00:00Z", "")));
        var m = post1("/v1/members/lookup", "{'member_id':'SYN-1'}").body().get("member");
        assertThat(m.get("risk_level").stringValue()).isEqualTo("High");
        assertThat(m.get("open_gaps").size()).isEqualTo(1);
    }

    @Test
    void worklistOrderIsGapsThenRiskThenLongestWait() throws Exception {
        post1("/v1/ingest/members", file(
                member("SYN-1", "'CBP'", "Very High", "2026-09-01T10:00:00Z", ""),
                member("SYN-2", "'CBP','GSD'", "Low", "2026-10-01T10:00:00Z", ""),
                member("SYN-3", "'CBP','GSD'", "High", "2026-11-01T10:00:00Z", ""),
                member("SYN-4", "'CBP','GSD'", "High", "2026-10-01T10:00:00-06:00", ""),
                member("SYN-5", "'CBP','GSD'", "High", null, ""),
                member("SYN-6", "", "Very High", null, ""),
                member("SYN-7", "'CBP','GSD','COL-E'", "Very High", null, "").replace("'do_not_contact':false", "'do_not_contact':true"),
                member("SYN-8", "'CBP','GSD','COL-E'", "Very High", null, "").replace("'active'", "'deceased'")));
        assertThat(worklist(50)).containsExactly("SYN-5", "SYN-4", "SYN-3", "SYN-2", "SYN-1");
        assertThat(worklist(2)).containsExactly("SYN-5", "SYN-4");
    }

    @Test
    void blockedMemberIsVisibleAndFlaggedButHasNoPhone() throws Exception {
        post1("/v1/ingest/members", file(member("SYN-1", "'CBP'", "High", null, "").replace("'do_not_contact':false", "'do_not_contact':true")));
        var m = post1("/v1/members/search", "{'last_name':'quill'}").body().get("members").get(0);
        assertThat(m.get("contactable").booleanValue()).isFalse();
        assertThat(m.get("block_reasons").get(0).stringValue()).isEqualTo("DO_NOT_CONTACT");
        assertThat(m.get("phone").isNull()).isTrue();
        assertThat(m.get("sms_allowed").booleanValue()).isFalse();
    }

    @Test
    void aCallOutcomeTakesTheMemberOffTheListAndIsRecordedOnce() throws Exception {
        post1("/v1/ingest/members", file(member("SYN-1", "'CBP'", "High", null, ""), member("SYN-2", "'CBP'", "Low", null, "")));
        String body = "{'member_id':'SYN-1','outcome':'voicemail','occurred_at':'" + Instant.now().minus(1, ChronoUnit.HOURS) + "'}";
        assertThat(send(post("/v1/outcomes"), "reader-key-1", body).body().get("accepted").intValue()).isEqualTo(1);
        assertThat(send(post("/v1/outcomes"), "reader-key-1", body).body().get("duplicates").intValue()).isEqualTo(1);
        assertThat(worklist(50)).containsExactly("SYN-2");
    }

    @Test
    void optOutNeedsAReviewAndTheReviewIsRefusedWhileTheSourceStillSaysNo() throws Exception {
        String optOut = member("SYN-1", "'CBP'", "High", "2026-10-01T10:00:00Z", "").replace("'do_not_contact':false", "'do_not_contact':true");
        String review = "{'member_id':'SYN-1','flag':'DO_NOT_CONTACT','reviewer':'compliance-1','reason':'member asked to opt in'}";
        post1("/v1/ingest/members", file(optOut));
        assertThat(post1("/v1/compliance-reviews", review).status()).isEqualTo(409);
        post1("/v1/ingest/members", file(member("SYN-1", "'CBP'", "High", "2026-11-01T10:00:00Z", "")));
        assertThat(worklist(50)).isEmpty();
        assertThat(send(post("/v1/compliance-reviews"), "reader-key-1", review).status()).isEqualTo(403);
        assertThat(post1("/v1/compliance-reviews", review).status()).isEqualTo(200);
        assertThat(worklist(50)).containsExactly("SYN-1");
        post1("/v1/ingest/members", file(optOut)); // the reviewed row arriving again is not a new opt-out
        assertThat(worklist(50)).containsExactly("SYN-1");
        assertThat(post1("/v1/members/audit", "{'member_id':'SYN-1'}").body().size()).isEqualTo(3);
    }

    @Test
    void aRejectedRowIsOneDeadLetterAndCanBeReplayedAfterACorrection() throws Exception {
        String bad = "{'data':[{'member_id':'SYN-1','code':'CBP','service_date':'2026-13-45','note':'closes_gap'}]}";
        post1("/v1/ingest/members", file(member("SYN-1", "'CBP'", "High", null, "")));
        post1("/v1/ingest/claims", bad);
        post1("/v1/ingest/claims", bad);
        var letters = send(get("/v1/dead-letters"), "admin-key-1", null).body();
        assertThat(letters.size()).isEqualTo(1);
        assertThat(letters.get(0).get("reason_code").stringValue()).isEqualTo("SERVICE_DATE_INVALID");
        String url = "/v1/dead-letters/" + letters.get(0).get("id").stringValue() + "/replay";
        assertThat(post1(url, null).body().get("status").stringValue()).isEqualTo("OPEN");
        assertThat(post1(url, "{'member_id':'SYN-1','code':'CBP','service_date':'2026-12-13','note':'closes_gap'}")
                .body().get("status").stringValue()).isEqualTo("RESOLVED");
        assertThat(worklist(50)).isEmpty();
    }

    @Test
    void leaveCoverMovesThePanelAndEndingItMovesItBack() throws Exception {
        post1("/v1/ingest/members", file(member("SYN-1", "'CBP'", "High", null, ""), member("SYN-2", "'CBP'", "Low", null, "")));
        assertThat(send(put("/v1/panel-cover"), "admin-key-1", "{'care_manager':'Cm A','cover_by':['Cm B','Cm C']}").body()
                .get("members_moved").intValue()).isEqualTo(2);
        assertThat(worklist(50)).isEmpty();
        send(put("/v1/panel-cover"), "admin-key-1", "{'care_manager':'Cm A','cover_by':[]}");
        assertThat(worklist(50)).containsExactly("SYN-1", "SYN-2");
    }

    @Test
    void oneTenantCannotSeeAnother() throws Exception {
        post1("/v1/ingest/members", file(member("SYN-1", "'CBP'", "High", null, "")));
        assertThat(send(post("/v1/members/lookup"), "admin-key-2", "{'member_id':'SYN-1'}").status()).isEqualTo(404);
        assertThat(send(get("/v1/status"), "admin-key-2", null).body().get("totals").get("members").intValue()).isZero();
        assertThat(send(post("/v1/members/lookup"), "demo-invented-data-only", "{'member_id':'SYN-1'}").status()).isEqualTo(404);
        assertThat(send(post("/v1/members/lookup"), null, "{'member_id':'SYN-1'}").status()).isEqualTo(401);
        assertThat(send(get("/v1/status"), "wrong", null).status()).isEqualTo(401);
        assertThat(send(get("/v1/status"), "reader-key-1", null).status()).isEqualTo(403);
    }

    @Test
    void logsAndErrorsCarryNoMemberDetails(CapturedOutput output) throws Exception {
        post1("/v1/ingest/members", file(member("SYN-77", "'CBP'", "High", null, ""), "{'member_id':'bad id Quillfeather'}"));
        post1("/v1/members/lookup", "{'member_id':'SYN-77'}");
        post1("/v1/members/search", "{'last_name':'Quillfeather'}");
        var broken = post1("/v1/ingest/members", "{'data':[{'last_name':'Quillfeather' oops");
        assertThat(broken.status()).isEqualTo(400);
        assertThat(broken.body().toString()).doesNotContain("Quill");
        assertThat(output.getAll()).contains("ingest_finished").doesNotContain("Quill", "Zelda", "SYN-77", "555-0101", "5550101");
    }

    @Test
    void theSampleFilesLoadWithTheDemoKey() throws Exception {
        String key = "demo-invented-data-only";
        for (String f : List.of("members/members_1", "members/members_2", "claims/claims")) {
            String[] p = f.split("/");
            String body = java.nio.file.Files.readString(java.nio.file.Path.of("samples", p[1] + ".json"));
            assertThat(send(post("/v1/ingest/" + p[0]), key, body).status()).isEqualTo(200);
        }
        var list = send(get("/v1/worklist").param("care_manager", "Demo A"), key, null).body().get("members");
        assertThat(list.valueStream().map(m -> m.get("member_id").stringValue()).toList())
                .containsExactly("DEMO-002", "DEMO-001", "DEMO-003", "DEMO-007");
        assertThat(send(get("/v1/status"), key, null).body().get("totals").get("open_rejects").intValue()).isEqualTo(2);
    }

    @Test
    void openPagesWorkWithoutAKey() throws Exception {
        assertThat(send(get("/"), null, null).status()).isEqualTo(200);
        assertThat(send(get("/admin.html"), null, null).status()).isEqualTo(200);
        assertThat(send(get("/actuator/health/liveness"), null, null).status()).isEqualTo(200);
        assertThat(send(get("/actuator/health/readiness"), null, null).body().get("status").stringValue()).isEqualTo("UP");
        assertThat(send(get("/metrics"), null, null).status()).isEqualTo(200);
    }
}
