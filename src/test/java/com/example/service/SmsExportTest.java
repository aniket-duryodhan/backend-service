package com.example.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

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
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {"app.tenant=t1", "app.api-key=admin-key-1", "app.api-keys=t2:admin-key-2",
        "app.reader-keys=t1:reader-key-1", "app.vendor-keys=t1:vendor-key-1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class SmsExportTest {

    static final String RUN = "{'requested_by':'test'}";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;

    @BeforeEach
    void clean() {
        jdbc.execute("truncate ingest_run, member_event, claim_event, data_issue, golden_member, merge_audit, dead_letter,"
                + " compliance_review, panel_cover, sms_export_ref, sms_export_run");
    }

    MockHttpServletResponse send(MockHttpServletRequestBuilder req, String key, String body) throws Exception {
        if (body != null) req.contentType("application/json").content(body.replace('\'', '"'));
        return mvc.perform(req.header("X-Api-Key", key)).andReturn().getResponse();
    }

    JsonNode export(String body) throws Exception {
        var res = send(post("/v1/exports/sms"), "admin-key-1", body);
        assertThat(res.getStatus()).isEqualTo(200);
        return json.readTree(res.getContentAsString());
    }

    static String member(int n, String at) {
        return "{'member_id':'SYN-" + n + "','first_name':'Zelda','last_name':'Quillfeather','preferred_language':'es','phone':'(816) 555-010" + n + "','care_manager':'Cm A',"
                + "'risk_level':'High','open_gaps':['CBP'],'last_contact_at':'" + at + "','contact_prefs':{'phone':true,'sms':true,'do_not_contact':false},"
                + "'enrollment_status':'active'}";
    }

    static String member(int n) { return member(n, "2026-11-01T10:00:00Z"); }

    void ingest(String... rows) throws Exception {
        assertThat(send(post("/v1/ingest/members"), "admin-key-1",
                "{'snapshot_date':'2026-12-14','data':[" + String.join(",", rows) + "]}").getStatus()).isEqualTo(200);
    }

    static List<String> phones(JsonNode export) {
        return export.get("rows").valueStream().map(r -> r.get("phone").stringValue()).toList();
    }

    @Test
    void onlyMembersWithAClearYesAreExportedAndEveryOtherIsCounted() throws Exception {
        ingest(member(1),
                member(2).replace("'do_not_contact':false", "'do_not_contact':true"),
                member(3).replace("'active'", "'deceased'"),
                member(4).replace("'sms':true", "'sms':false"),
                member(5).replace("'sms':true,", ""),
                member(6).replace("(816) 555-0106", "N/A"),
                member(7).replace("(816) 555-0107", "816-555-0102"), // same number as the opted-out member
                member(8).replace("'do_not_contact':false", "'do_not_contact':'no'"),
                member(9).replace("['CBP']", "[]"));
        var e = export(RUN);
        assertThat(phones(e)).containsExactly("+18165550101");
        assertThat(e.get("golden_records").intValue()).isEqualTo(9); // included plus excluded accounts for everyone
        assertThat(e.get("excluded").toString()).isEqualTo("{\"CONSENT_UNKNOWN\":1,\"DECEASED\":1,\"DO_NOT_CONTACT\":1,\"NO_OPEN_GAPS\":1,"
                + "\"NUMBER_SHARED_WITH_BLOCKED_MEMBER\":1,\"PHONE_UNUSABLE\":1,\"SMS_CONSENT_UNKNOWN\":1,\"SMS_OPT_OUT\":1}");
    }

    @Test
    void theFileHoldsAReferenceAPhoneAndALanguageAndNothingElse() throws Exception {
        ingest(member(1));
        var e = export(RUN);
        assertThat(e.get("rows").get(0).propertyNames()).containsExactlyInAnyOrder("ref", "phone", "language");
        assertThat(e.toString()).doesNotContain("SYN-1", "Quill", "CBP");
        String ref = e.get("rows").get(0).get("ref").stringValue();
        assertThat(send(post("/v1/exports/sms"), "admin-key-1", "{'requested_by':'test','format':'csv'}").getContentAsString())
                .isEqualTo("ref,phone,language\n" + ref + ",+18165550101,es\n");
        assertThat(send(post("/v1/exports/sms/match"), "admin-key-1", "{'ref':'" + ref + "'}").getContentAsString()).contains("SYN-1");
        assertThat(send(post("/v1/exports/sms/match"), "admin-key-2", "{'ref':'" + ref + "'}").getStatus()).isEqualTo(404);
    }

    @Test
    void aSecondPullIsTheSameUntilConsentChangesThenTheMemberIsWithdrawn() throws Exception {
        ingest(member(1), member(2));
        var first = export(RUN);
        assertThat(export(RUN).get("rows")).isEqualTo(first.get("rows"));

        ingest(member(2, "2026-12-01T10:00:00Z").replace("'do_not_contact':false", "'do_not_contact':true"));
        for (int i = 0; i < 2; i++) { // still withdrawn on the next pull, in case one was missed
            var next = export(RUN);
            assertThat(phones(next)).containsExactly("+18165550101");
            assertThat(next.get("withdrawn").size()).isEqualTo(1);
        }
    }

    @Test
    void aDryRunReturnsCountsOnlyAndEveryRunIsAudited() throws Exception {
        ingest(member(1), member(2).replace("'sms':true", "'sms':false"));
        var dry = export("{'requested_by':'test','dry_run':true}");
        assertThat(dry.get("row_count").intValue()).isEqualTo(1);
        assertThat(dry.has("rows")).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from sms_export_ref", Integer.class)).isZero();
        export(RUN);
        var runs = json.readTree(send(get("/v1/exports/sms/runs"), "admin-key-1", null).getContentAsString());
        assertThat(runs.size()).isEqualTo(2);
        assertThat(runs.get(1).get("requested_by").stringValue()).isEqualTo("test");
        assertThat(runs.get(1).get("excluded").get("SMS_OPT_OUT").intValue()).isEqualTo(1);
    }

    @Test
    void theVendorKeyOpensTheExportAndNothingElse(CapturedOutput output) throws Exception {
        ingest(member(1));
        var res = send(post("/v1/exports/sms"), "vendor-key-1", RUN);
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(res.getContentAsString()).doesNotContain("excluded");
        assertThat(send(post("/v1/members/lookup"), "vendor-key-1", "{'member_id':'SYN-1'}").getStatus()).isEqualTo(403);
        assertThat(send(post("/v1/exports/sms/match"), "vendor-key-1", "{'ref':'x'}").getStatus()).isEqualTo(403);
        assertThat(send(get("/v1/status"), "vendor-key-1", null).getStatus()).isEqualTo(403);
        assertThat(send(post("/v1/exports/sms"), "reader-key-1", RUN).getStatus()).isEqualTo(403);
        assertThat(output.getAll()).contains("sms_export_finished").doesNotContain("5550101", "SYN-1", "Quill");
    }

    @Test
    void theFlagSwitchesItOff() {
        var off = new SmsExportController(null, null, null, null, false);
        assertThat(org.junit.jupiter.api.Assertions.assertThrows(ApiException.class,
                () -> off.export("t1", "admin", json.readTree("{}"))).code).isEqualTo("SMS_EXPORT_DISABLED");
    }
}
