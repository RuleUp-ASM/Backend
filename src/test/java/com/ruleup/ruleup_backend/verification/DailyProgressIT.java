package com.ruleup.ruleup_backend.verification;

import com.ruleup.ruleup_backend.TestcontainersConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;

/**
 * 오늘 하루 진행률(dailyProgress) — 홈 진행률 목록과 상세 「오늘 인증」이 <b>같은 값</b>을 내리는지,
 * 성공이 확정된 뒤 숫자가 그때 값으로 고정되는지를 API 끝에서 본다.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class DailyProgressIT extends VerificationApiSupport {

    @Autowired WebApplicationContext wac;
    @Autowired JdbcTemplate jdbcTemplate;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();
    }

    @Override protected MockMvc mvc() { return mvc; }
    @Override protected JdbcTemplate jdbc() { return jdbcTemplate; }

    private void sync(String token, List<Map<String, Object>> signals) throws Exception {
        MvcResult res = postJsonAuth("/api/v1/verifications/sync", token, syncBody(signals));
        assertThat(res.getResponse().getStatus()).isEqualTo(200);
    }

    /** 걸음 기록 1건 — 같은 recordId 로 다시 보내면 갱신이다. */
    private static Map<String, Object> steps(String recordId, double value, Instant from, Instant to) {
        Map<String, Object> reading = new LinkedHashMap<>();
        reading.put("recordId", recordId);
        reading.put("metric", "STEPS");
        reading.put("value", value);
        reading.put("unit", "count");
        reading.put("startTime", from.toString());
        reading.put("endTime", to.toString());
        reading.put("origin", Map.of("dataOrigin", "com.sec.android.app.shealth",
                "recordingMethod", "AUTO", "device", "WATCH"));
        Map<String, Object> signal = new LinkedHashMap<>();
        signal.put("type", "HEALTH");
        signal.put("recordId", recordId);
        signal.put("observedAt", to.toString());
        signal.put("readings", List.of(reading));
        return signal;
    }

    private Map<String, Object> todayProgress(String token, UUID challengeId) throws Exception {
        MvcResult res = getAuth("/api/v1/challenges/" + challengeId + "/verifications/today", token);
        assertThat(res.getResponse().getStatus()).isEqualTo(200);
        return read(res, "$.data.dailyProgress");
    }

    private Map<String, Object> homeProgress(String token, UUID challengeId) throws Exception {
        MvcResult res = getAuth("/api/v1/verifications/progress", token);
        assertThat(res.getResponse().getStatus()).isEqualTo(200);
        List<Map<String, Object>> matched =
                read(res, "$.data.challenges[?(@.challengeId == '" + challengeId + "')].dailyProgress");
        assertThat(matched).hasSize(1);
        return matched.get(0);
    }

    private static String kst(Instant at) {
        return ZonedDateTime.ofInstant(at, KST).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    @Test
    @DisplayName("걸음 — 홈과 상세가 같은 숫자를 내리고, measuredAt 은 반영된 마지막 측정 시각이다")
    void homeAndDetailAgree() throws Exception {
        Member me = member(uniq("daily-steps"));
        UUID challenge = insertAutoChallenge(me.id(), "HEALTH", "HC_RECORD", "{\"metric\":\"STEPS\",\"steps\":10000}");
        insertReadyMember(challenge, me.id(), null, null);

        // 아직 신호가 없다 — 목표는 보이고 쌓인 양은 0 이다.
        Map<String, Object> before = todayProgress(me.token(), challenge);
        assertThat(before).containsEntry("metric", "STEPS").containsEntry("unit", "STEP")
                .containsEntry("goalType", "AT_LEAST").containsEntry("current", 0)
                .containsEntry("target", 10000).containsEntry("rate", 0);
        assertThat(before.get("measuredAt")).isNull();

        Instant walkedUntil = todayAt(0, 40);
        sync(me.token(), List.of(steps("walk-1", 5000, todayAt(0, 10), walkedUntil)));

        Map<String, Object> detail = todayProgress(me.token(), challenge);
        assertThat(detail).containsEntry("current", 5000).containsEntry("target", 10000)
                .containsEntry("rate", 50).containsEntry("measuredAt", kst(walkedUntil));
        assertThat(homeProgress(me.token(), challenge))
                .as("홈 카드와 상세 카드 숫자가 어긋나면 안 된다").isEqualTo(detail);
    }

    @Test
    @DisplayName("성공이 확정되면 그때 값으로 고정된다 — 더 걸어도 숫자가 오르지 않는다")
    void frozenAfterSuccess() throws Exception {
        Member me = member(uniq("daily-frozen"));
        UUID challenge = insertAutoChallenge(me.id(), "HEALTH", "HC_RECORD", "{\"metric\":\"STEPS\",\"steps\":10000}");
        insertReadyMember(challenge, me.id(), null, null);

        sync(me.token(), List.of(steps("walk-1", 10000, todayAt(0, 10), todayAt(0, 40))));
        sync(me.token(), List.of(steps("walk-1", 12000, todayAt(0, 10), todayAt(0, 50))));

        MvcResult res = getAuth("/api/v1/challenges/" + challenge + "/verifications/today", me.token());
        assertThat((String) read(res, "$.data.status")).isEqualTo("DONE");
        assertThat((Integer) read(res, "$.data.dailyProgress.current")).isEqualTo(10000);
        assertThat((Integer) read(res, "$.data.dailyProgress.rate")).isEqualTo(100);
    }

    @Test
    @DisplayName("기상처럼 하루에 쌓이는 양이 없는 루틴은 null 이다")
    void nullForWake() throws Exception {
        Member me = member(uniq("daily-wake"));
        UUID challenge = insertAutoChallenge(me.id(), "WAKE", "HC_RECORD", "{\"target_time\":\"07:00\"}");
        insertReadyMember(challenge, me.id(), null, null);

        assertThat(todayProgress(me.token(), challenge)).isNull();
        assertThat(homeProgress(me.token(), challenge)).isNull();
    }
}
