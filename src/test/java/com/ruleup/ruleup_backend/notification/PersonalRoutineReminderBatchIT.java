package com.ruleup.ruleup_backend.notification;

import com.ruleup.ruleup_backend.TestcontainersConfiguration;
import com.ruleup.ruleup_backend.notification.domain.Notification;
import com.ruleup.ruleup_backend.notification.domain.NotificationMute;
import com.ruleup.ruleup_backend.notification.domain.NotificationType;
import com.ruleup.ruleup_backend.notification.reminder.PersonalRoutineReminderBatch;
import com.ruleup.ruleup_backend.notification.reminder.ReminderTimePolicy;
import com.ruleup.ruleup_backend.notification.reminder.RoutineReminderTime;
import com.ruleup.ruleup_backend.notification.repository.NotificationMuteRepository;
import com.ruleup.ruleup_backend.notification.repository.NotificationRepository;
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
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;

/**
 * 맞춤 시간 리마인더 tick — 노션 「알림 개인화 추가」 백엔드 11절 IT 케이스.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, NotificationTestQueue.class})
class PersonalRoutineReminderBatchIT extends VerificationApiSupport {

    @Autowired WebApplicationContext wac;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PersonalRoutineReminderBatch batch;
    @Autowired RoutineReminderTimeRepository timeRepository;
    @Autowired NotificationRepository notificationRepository;
    @Autowired NotificationMuteRepository muteRepository;
    @Autowired NotificationTestQueue.Recording queue;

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

    private static Instant at(int hour, int minute) {
        return today().atTime(LocalTime.of(hour, minute)).atZone(KST).toInstant();
    }

    /** 수동 방 하나에 참여하고 그 멤버십에 맞춤 발송 시각을 준다. */
    private Room room(UUID userId, String title, int remindMinute, boolean holdout) {
        UUID challengeId = insertChallenge(userId, "EXERCISE", "ACTIVE", "GROUP");
        jdbc().update("UPDATE challenges SET title = ?, ai_title = ? WHERE id = ?", title, title, bytes(challengeId));
        UUID memberId = insertReadyMember(challengeId, userId, null, null);
        RoutineReminderTime row = RoutineReminderTime.of(memberId, userId);
        row.apply(new ReminderTimePolicy.Eligible(remindMinute + 30, remindMinute, 6, 0), holdout, Instant.now());
        timeRepository.save(row);
        return new Room(challengeId, memberId);
    }

    private record Room(UUID challengeId, UUID memberId) {}

    private List<Notification> personal(UUID userId) {
        return notificationRepository.findByUserIdOrderByIdDesc(userId).stream()
                .filter(n -> NotificationType.ROUTINE_REMINDER_PERSONAL.name().equals(n.getType()))
                .toList();
    }

    @Test
    @DisplayName("발송 시각이 걸린 tick 에만 나간다 — 18:39 실행도 18:30 tick 이고, 18:20·18:40 tick 은 아니다")
    void tickBoundary() throws Exception {
        Member me = member(uniq("prb1"));
        Room room = room(me.id(), "독서", 18 * 60 + 30, false);

        batch.send(at(18, 20));
        batch.send(at(18, 40));
        assertThat(personal(me.id())).isEmpty();

        batch.send(at(18, 39));
        assertThat(personal(me.id())).singleElement().satisfies(n -> {
            assertThat(n.getTitle()).isEqualTo("곧 평소 루틴 시간이에요");
            assertThat(n.getBody()).contains("독서");
            assertThat(n.getDeeplink()).isEqualTo("ruleup://challenges/" + room.challengeId());
            assertThat(n.getChallengeId()).isEqualTo(room.challengeId());
            assertThat(n.getDedupKey()).isEqualTo("ROUTINE_REMINDER_PERSONAL:" + me.id() + ":" + today() + ":P1830");
        });
    }

    @Test
    @DisplayName("같은 tick 을 다시 돌려도 한 건이다 — 같은 tick 의 두 방은 한 건으로 묶인다")
    void oneReminderPerUserPerTick() throws Exception {
        Member me = member(uniq("prb2"));
        room(me.id(), "물 마시기", 12 * 60, false);
        room(me.id(), "러닝", 12 * 60 + 5, false);

        batch.send(at(12, 0));
        batch.send(at(12, 0));

        assertThat(personal(me.id())).singleElement()
                .satisfies(n -> assertThat(n.getBody()).contains("물 마시기").contains("러닝"));
    }

    @Test
    @DisplayName("오늘 이미 체크한 멤버십·판정 대상일이 아닌 방·탈퇴한 멤버십·홀드아웃은 보내지 않는다")
    void excludesSettledNonTargetLeftAndHoldout() throws Exception {
        Member checked = member(uniq("prb3a"));
        Room c = room(checked.id(), "명상", 9 * 60, false);
        jdbc().update("INSERT INTO VerificationDaily (id, challengeMemberId, challengeId, userId, targetDate, status, method) "
                        + "VALUES (?, ?, ?, ?, ?, 'SUCCESS', 'SELF_CHECK')",
                bytes(UUID.randomUUID()), bytes(c.memberId()), bytes(c.challengeId()), bytes(checked.id()), today());

        Member offDay = member(uniq("prb3b"));
        Room o = room(offDay.id(), "영어", 9 * 60, false);
        // 내일 시작하는 방 — 오늘은 판정 대상일이 아니다(기간 밖)
        jdbc().update("UPDATE challenges SET start_date = ? WHERE id = ?", today().plusDays(1), bytes(o.challengeId()));

        Member left = member(uniq("prb3c"));
        Room l = room(left.id(), "스트레칭", 9 * 60, false);
        jdbc().update("UPDATE challenge_members SET status = 'LEFT' WHERE id = ?", bytes(l.memberId()));

        Member held = member(uniq("prb3d"));
        room(held.id(), "일기", 9 * 60, true);

        batch.send(at(9, 0));

        assertThat(personal(checked.id())).isEmpty();
        assertThat(personal(offDay.id())).isEmpty();
        assertThat(personal(left.id())).isEmpty();
        assertThat(personal(held.id())).isEmpty();
    }

    @Test
    @DisplayName("방을 음소거해도 알림 센터에는 쌓인다 — 푸시만 발송 단계가 막는다")
    void mutedStillStored() throws Exception {
        Member me = member(uniq("prb4"));
        Room room = room(me.id(), "산책", 14 * 60, false);
        muteRepository.save(NotificationMute.of(me.id(), room.challengeId(), Instant.now()));

        batch.send(at(14, 0));

        assertThat(personal(me.id())).hasSize(1);
    }

    @Test
    @DisplayName("푸시 만료는 tick + 60분, 단 21:00 을 넘지 않는다")
    void pushExpiry() throws Exception {
        Member early = member(uniq("prb5a"));
        room(early.id(), "물", 10 * 60 + 10, false);
        Member late = member(uniq("prb5b"));
        room(late.id(), "일기", 20 * 60 + 30, false);

        batch.send(at(10, 10));
        batch.send(at(20, 30));

        UUID earlyId = personal(early.id()).getFirst().getId();
        UUID lateId = personal(late.id()).getFirst().getId();
        assertThat(queue.sent).filteredOn(m -> m.id().equals(earlyId)).singleElement()
                .satisfies(m -> assertThat(m.expiresAt()).isEqualTo(at(11, 10)));
        assertThat(queue.sent).filteredOn(m -> m.id().equals(lateId)).singleElement()
                .satisfies(m -> assertThat(m.expiresAt()).isEqualTo(at(21, 0)));
    }

    @Test
    @DisplayName("발송 창 밖(08:00 전·21:00 이후) tick 은 아무것도 하지 않는다")
    void outsideWindowIsNoop() throws Exception {
        assertThat(batch.send(at(7, 50))).isZero();
        assertThat(batch.send(at(21, 0))).isZero();
    }
}
