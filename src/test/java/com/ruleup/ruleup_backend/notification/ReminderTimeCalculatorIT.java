package com.ruleup.ruleup_backend.notification;

import com.ruleup.ruleup_backend.TestcontainersConfiguration;
import com.ruleup.ruleup_backend.common.DbTime;
import com.ruleup.ruleup_backend.common.UuidGenerator;
import com.ruleup.ruleup_backend.notification.reminder.ReminderTimeCalculator;
import com.ruleup.ruleup_backend.notification.reminder.ReminderTimePolicy;
import com.ruleup.ruleup_backend.notification.reminder.RoutineReminderTime;
import com.ruleup.ruleup_backend.notification.repository.RoutineReminderTimeRepository;
import com.ruleup.ruleup_backend.verification.VerificationApiSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;

/**
 * 맞춤 리마인더 대표 시각 계산 — 수동 방 멤버십만, 최근 28일 수동 체크 시각으로 행을 만들고 지운다.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, NotificationTestQueue.class})
class ReminderTimeCalculatorIT extends VerificationApiSupport {

    @Autowired WebApplicationContext wac;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired ReminderTimeCalculator calculator;
    @Autowired RoutineReminderTimeRepository timeRepository;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();
    }

    @Override protected MockMvc mvc() { return mvc; }
    @Override protected JdbcTemplate jdbc() { return jdbcTemplate; }

    private static LocalDate today() {
        return LocalDate.now(KST);
    }

    /** 오늘 활성인 수동 방 멤버십. */
    private UUID manualMember(UUID userId) {
        UUID room = insertChallenge(userId, "EXERCISE", "ACTIVE", "GROUP");
        return insertReadyMember(room, userId, null, null);
    }

    private UUID challengeOf(UUID memberId) {
        return jdbc().queryForObject("SELECT challenge_id FROM challenge_members WHERE id = ?",
                (rs, i) -> uuid(rs.getBytes(1)), bytes(memberId));
    }

    /** daysAgo 일 전 KST minute 분에 수동 체크 성공. */
    private void manualCheck(UUID userId, UUID memberId, int daysAgo, int minute, String via) {
        LocalDate date = today().minusDays(daysAgo);
        Instant at = date.atStartOfDay(KST).plusMinutes(minute).toInstant();
        jdbc().update("INSERT INTO VerificationDaily (id, challengeMemberId, challengeId, userId, targetDate, status, "
                        + "method, verifiedVia, verifiedAt) VALUES (?, ?, ?, ?, ?, 'SUCCESS', 'SELF_CHECK', ?, ?)",
                bytes(UUID.randomUUID()), bytes(memberId), bytes(challengeOf(memberId)), bytes(userId), date,
                via, DbTime.utc(at));
    }

    private void checksAt(UUID userId, UUID memberId, int count, int minute) {
        for (int d = 1; d <= count; d++) manualCheck(userId, memberId, d, minute, "MANUAL");
    }

    private static UUID uuid(byte[] b) {
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(b);
        return new UUID(bb.getLong(), bb.getLong());
    }

    @Test
    @DisplayName("수동 체크 6회가 12:40 에 몰려 있으면 평소 12:40 · 발송 12:10 행이 생긴다")
    void createsRowFromManualChecks() throws Exception {
        Member me = member(uniq("rtc1"));
        UUID memberId = manualMember(me.id());
        checksAt(me.id(), memberId, 6, 12 * 60 + 40);

        calculator.calculate();

        assertThat(timeRepository.findById(memberId)).get().satisfies(t -> {
            assertThat(t.getUserId()).isEqualTo(me.id());
            assertThat(t.getUsualMinute()).isEqualTo(760);
            assertThat(t.getRemindMinute()).isEqualTo(730);
            assertThat(t.getSampleCount()).isEqualTo(6);
            assertThat(t.getSpreadMinutes()).isZero();
            assertThat(t.isHoldout()).isEqualTo(ReminderTimePolicy.holdout(me.id()));
        });
    }

    @Test
    @DisplayName("표본이 모자라면 행이 없고, 있던 행도 지운다 — 이의 인용(APPEAL)·29일 전 체크는 표본이 아니다")
    void removesWhenSamplesShort() throws Exception {
        Member me = member(uniq("rtc2"));
        UUID memberId = manualMember(me.id());
        checksAt(me.id(), memberId, 5, 600);
        manualCheck(me.id(), memberId, 6, 600, "APPEAL");
        manualCheck(me.id(), memberId, 29, 600, "MANUAL");

        calculator.calculate();
        assertThat(timeRepository.findById(memberId)).isEmpty();

        manualCheck(me.id(), memberId, 7, 600, "MANUAL");
        calculator.calculate();
        assertThat(timeRepository.findById(memberId)).isPresent();

        // 오늘 체크가 들어가도 창은 어제까지다 — 창 밖으로 하나 밀어내면 다시 5회가 되어 지워진다.
        jdbc().update("UPDATE VerificationDaily SET targetDate = ? WHERE challengeMemberId = ? AND targetDate = ?",
                today().minusDays(40), bytes(memberId), today().minusDays(7));
        calculator.calculate();
        assertThat(timeRepository.findById(memberId)).isEmpty();
    }

    @Test
    @DisplayName("리마인더를 받고 20분 안에 한 체크는 표본에서 빠진다 — 고정 슬롯으로 되돌아가지 않게")
    void reminderShadowExcluded() throws Exception {
        Member me = member(uniq("rtc3"));
        UUID memberId = manualMember(me.id());
        checksAt(me.id(), memberId, 5, 15 * 60);
        manualCheck(me.id(), memberId, 6, 8 * 60 + 5, "MANUAL");
        Instant reminderAt = today().minusDays(6).atStartOfDay(KST).plusHours(8).toInstant();
        jdbc().update("INSERT INTO notifications (id, user_id, tab, type, toggle_group, title, body, dedup_key, created_at) "
                        + "VALUES (?, ?, 0, 'ROUTINE_REMINDER', 'NONE', 't', 'b', ?, ?)",
                bytes(UuidGenerator.lowerBoundAt(reminderAt)), bytes(me.id()), "rtc3:" + UUID.randomUUID(),
                DbTime.utc(reminderAt));

        calculator.calculate();

        assertThat(timeRepository.findById(memberId)).isEmpty();
    }

    @Test
    @DisplayName("자동 인증 방은 대상이 아니고, 이번 계산이 보지 않은 행은 지운다")
    void autoRoomAndStaleRowsRemoved() throws Exception {
        Member me = member(uniq("rtc4"));
        UUID auto = insertAutoChallenge(me.id(), "GPS_PRESENCE", "GPS", "{}");
        UUID autoMember = insertReadyMember(auto, me.id(), null, null);
        checksAt(me.id(), autoMember, 6, 700);

        UUID gone = UUID.randomUUID();
        RoutineReminderTime stale = RoutineReminderTime.of(gone, me.id());
        stale.apply(new ReminderTimePolicy.Eligible(700, 670, 6, 0), false, Instant.now().minusSeconds(86_400));
        timeRepository.save(stale);

        calculator.calculate();

        assertThat(timeRepository.findById(autoMember)).isEmpty();
        assertThat(timeRepository.findById(gone)).isEmpty();
    }

    @Test
    @DisplayName("다시 계산해도 값이 같다 — 히스테리시스 안의 흔들림은 기존 평소 시각을 지킨다")
    void stableAcrossRuns() throws Exception {
        Member me = member(uniq("rtc5"));
        UUID memberId = manualMember(me.id());
        checksAt(me.id(), memberId, 6, 19 * 60);

        calculator.calculate();
        // 중앙값을 19:20 으로 옮긴다(20분 차이) — 기존 19:00 유지
        jdbc().update("UPDATE VerificationDaily SET verifiedAt = DATE_ADD(verifiedAt, INTERVAL 20 MINUTE) "
                + "WHERE challengeMemberId = ?", bytes(memberId));
        calculator.calculate();

        assertThat(timeRepository.findById(memberId)).get().satisfies(t -> {
            assertThat(t.getUsualMinute()).isEqualTo(19 * 60);
            assertThat(t.getRemindMinute()).isEqualTo(18 * 60 + 30);
        });
    }
}
