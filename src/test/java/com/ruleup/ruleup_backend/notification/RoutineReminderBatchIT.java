package com.ruleup.ruleup_backend.notification;

import com.ruleup.ruleup_backend.notification.repository.NotificationRepository;
import com.ruleup.ruleup_backend.notification.repository.NotificationMuteRepository;
import com.ruleup.ruleup_backend.TestcontainersConfiguration;
import com.ruleup.ruleup_backend.challenge.ChallengeApiSupport;
import com.ruleup.ruleup_backend.notification.domain.Notification;
import com.ruleup.ruleup_backend.notification.domain.NotificationMute;
import com.ruleup.ruleup_backend.notification.domain.NotificationType;
import com.ruleup.ruleup_backend.notification.reminder.ReminderSlot;
import com.ruleup.ruleup_backend.notification.reminder.RoutineReminderBatch;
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
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;

/**
 * 루틴 리마인더 — 08:00 · 12:00 · 19:00 KST.
 *
 * <p>계약은 셋이다. ① <b>유저당 슬롯당 한 건</b>(스펙의 규모 산정 6만 건이 이 모양을 전제한다)
 * ② <b>음소거한 방은 집계에서 빠지고</b>, 전부 음소거면 리마인더 자체가 없다
 * ③ {@code dedup_key} 에 슬롯이 있어 <b>재실행이 두 줄로 쌓이지 않는다</b>.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, NotificationTestQueue.class})
class RoutineReminderBatchIT extends ChallengeApiSupport {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    @Autowired WebApplicationContext wac;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired RoutineReminderBatch batch;
    @Autowired NotificationRepository notificationRepository;
    @Autowired NotificationMuteRepository muteRepository;
    @Autowired NotificationTestQueue.Recording queue;
    @Autowired com.ruleup.ruleup_backend.notification.repository.RoutineReminderTimeRepository timeRepository;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(wac).apply(springSecurity()).build();
    }

    @Override
    protected MockMvc mvc() {
        return mvc;
    }

    @Override
    protected JdbcTemplate jdbc() {
        return jdbcTemplate;
    }

    /**
     * 오늘 판정 대상이고 아직 인증하지 않은 방 하나.
     *
     * <p>{@code setup_status} 를 READY 로 올린다. 셋업이 끝나지 않은 멤버는 <b>판정 자체가
     * 스킵</b>되므로 리마인더 대상이 아니고, 그쪽은 셋업 유도 고스트 푸시가 따로 맡는다.
     */
    private UUID joinedRoom(UUID userId) {
        UUID challengeId = insertChallenge(userId, "HEALTH", "ACTIVE", "GROUP");
        insertActiveMembership(challengeId, userId, "OWNER");
        jdbcTemplate.update("UPDATE challenge_members SET setup_status = 'READY' "
                + "WHERE challenge_id = ? AND user_id = ?", bytes(challengeId), bytes(userId));
        return challengeId;
    }

    private List<Notification> reminders(UUID userId) {
        return notificationRepository.findByUserIdOrderByIdDesc(userId).stream()
                .filter(n -> NotificationType.ROUTINE_REMINDER.name().equals(n.getType()))
                .toList();
    }

    private static Instant slotTime(ReminderSlot slot) {
        return LocalDateTime.of(LocalDate.now(KST), java.time.LocalTime.of(slot.hour(), 0))
                .atZone(KST).toInstant();
    }

    @Test
    @DisplayName("오늘 미인증 루틴이 있으면 리마인더가 적재된다 — 딥링크는 방을 가리킨다")
    void remindsPendingRoutine() throws Exception {
        Member me = member(uniq("rm1"));
        UUID challengeId = joinedRoom(me.id());

        batch.send(slotTime(ReminderSlot.MORNING));

        assertThat(reminders(me.id())).singleElement().satisfies(n -> {
            assertThat(n.getDeeplink()).isEqualTo("ruleup://challenges/" + challengeId);
            assertThat(n.getChallengeId()).isEqualTo(challengeId);
            assertThat(n.getDedupKey()).contains(ReminderSlot.MORNING.name());
        });
    }

    @Test
    @DisplayName("큐 메시지에 푸시 만료 시각(슬롯 + 60분)이 실린다 — 21시를 넘긴 19시 리마인더가 다음 날 울리지 않게")
    void carriesPushExpiry() throws Exception {
        Member me = member(uniq("rmx"));
        UUID challengeId = joinedRoom(me.id());

        batch.send(slotTime(ReminderSlot.EVENING));

        UUID id = reminders(me.id()).getFirst().getId();
        assertThat(queue.sent).filteredOn(m -> m.id().equals(id)).singleElement()
                .satisfies(m -> {
                    assertThat(m.challengeId()).isEqualTo(challengeId);
                    assertThat(m.expiresAt()).isEqualTo(slotTime(ReminderSlot.EVENING).plusSeconds(3600));
                });
    }

    @Test
    @DisplayName("같은 슬롯을 다시 돌려도 두 줄로 쌓이지 않는다 — 멀티 태스크 중복 실행을 이 UNIQUE 로 막는다")
    void rerunIsIdempotent() throws Exception {
        Member me = member(uniq("rm2"));
        joinedRoom(me.id());

        batch.send(slotTime(ReminderSlot.MORNING));
        batch.send(slotTime(ReminderSlot.MORNING));

        assertThat(reminders(me.id())).hasSize(1);
    }

    @Test
    @DisplayName("슬롯이 다르면 각각 나간다 — 키에 슬롯이 있어 억제가 필요 없다")
    void differentSlotsAreSeparate() throws Exception {
        Member me = member(uniq("rm3"));
        joinedRoom(me.id());

        batch.send(slotTime(ReminderSlot.MORNING));
        batch.send(slotTime(ReminderSlot.NOON));

        assertThat(reminders(me.id())).hasSize(2);
    }

    @Test
    @DisplayName("여러 방에 미인증 루틴이 있어도 한 건이다 — 유저당 슬롯당 하나")
    void oneReminderPerUserPerSlot() throws Exception {
        Member me = member(uniq("rm4"));
        joinedRoom(me.id());
        joinedRoom(me.id());
        joinedRoom(me.id());

        batch.send(slotTime(ReminderSlot.EVENING));

        assertThat(reminders(me.id())).hasSize(1);
    }

    @Test
    @DisplayName("남은 루틴의 이름과 개수가 문구에 실린다 — 넷 이상이면 셋까지 이름, 나머지는 「외 N개」")
    void listsPendingRoutineNames() throws Exception {
        Member me = member(uniq("rm9"));
        List<String> titles = List.of("물 마시기", "러닝", "독서", "명상");
        java.util.TreeMap<UUID, String> byId = new java.util.TreeMap<>();
        for (String title : titles) {
            UUID id = joinedRoom(me.id());
            jdbcTemplate.update("UPDATE challenges SET title = ?, ai_title = ? WHERE id = ?", title, title, bytes(id));
            byId.put(id, title);
        }
        List<String> ordered = List.copyOf(byId.values());

        batch.send(slotTime(ReminderSlot.EVENING));

        assertThat(reminders(me.id())).singleElement().satisfies(n -> {
            assertThat(n.getTitle()).isEqualTo("오늘 인증할 루틴이 4개 남았어요");
            assertThat(n.getBody()).isEqualTo("남은 루틴: " + String.join(", ", ordered.subList(0, 3))
                    + " 외 1개. 오늘이 지나기 전에 인증해주세요.");
        });
    }

    @Test
    @DisplayName("참여 방을 전부 음소거해도 알림 센터에는 쌓인다 — 푸시만 발송 단계 음소거 판정이 막는다")
    void allMutedStillStoredInInbox() throws Exception {
        Member me = member(uniq("rm5"));
        UUID challengeId = joinedRoom(me.id());
        muteRepository.save(NotificationMute.of(me.id(), challengeId, Instant.now()));

        batch.send(slotTime(ReminderSlot.MORNING));

        // 09-28 결정(QA NOTI-03): 음소거는 예외 없이 푸시만 막는다. 대표 챌린지가 음소거한 방이라
        // DispatchDecision 이 MUTED 로 푸시를 거른다.
        assertThat(reminders(me.id())).singleElement()
                .satisfies(n -> assertThat(n.getChallengeId()).isEqualTo(challengeId));
    }

    @Test
    @DisplayName("음소거하지 않은 방이 하나라도 남으면 그 방을 대표로 보낸다 — 푸시가 막히지 않게")
    void partialMuteStillReminds() throws Exception {
        Member me = member(uniq("rm6"));
        UUID muted = joinedRoom(me.id());
        UUID open = joinedRoom(me.id());
        muteRepository.save(NotificationMute.of(me.id(), muted, Instant.now()));

        batch.send(slotTime(ReminderSlot.MORNING));

        assertThat(reminders(me.id())).singleElement()
                .satisfies(n -> assertThat(n.getChallengeId()).isEqualTo(open));
    }

    @Test
    @DisplayName("참여 중인 방이 없으면 대상이 아니다")
    void noRoomsNoReminder() throws Exception {
        Member me = member(uniq("rm7"));

        batch.send(slotTime(ReminderSlot.MORNING));

        assertThat(reminders(me.id())).isEmpty();
    }

    // ===== 맞춤 시간 리마인더와의 배분 =====

    private UUID memberIdOf(UUID challengeId, UUID userId) {
        return jdbcTemplate.queryForObject("SELECT id FROM challenge_members WHERE challenge_id = ? AND user_id = ?",
                (rs, i) -> { java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(rs.getBytes(1)); return new UUID(b.getLong(), b.getLong()); },
                bytes(challengeId), bytes(userId));
    }

    private void personalize(UUID challengeId, UUID userId, int remindMinute, boolean holdout) {
        com.ruleup.ruleup_backend.notification.reminder.RoutineReminderTime row =
                com.ruleup.ruleup_backend.notification.reminder.RoutineReminderTime.of(memberIdOf(challengeId, userId), userId);
        row.apply(new com.ruleup.ruleup_backend.notification.reminder.ReminderTimePolicy.Eligible(
                remindMinute + 30, remindMinute, 6, 0), holdout, Instant.now());
        timeRepository.save(row);
    }

    @Test
    @DisplayName("맞춤 적용 멤버십은 08·12시에서 빠진다 — 다른 방이 남아 있으면 그 방만으로 한 건이 간다")
    void personalMembershipSkipsMorningAndNoon() throws Exception {
        Member solo = member(uniq("rmp1"));
        UUID only = joinedRoom(solo.id());
        personalize(only, solo.id(), 10 * 60, false);

        Member mixed = member(uniq("rmp2"));
        UUID personal = joinedRoom(mixed.id());
        UUID fixed = joinedRoom(mixed.id());
        personalize(personal, mixed.id(), 10 * 60, false);

        batch.send(slotTime(ReminderSlot.MORNING));
        batch.send(slotTime(ReminderSlot.NOON));

        assertThat(reminders(solo.id())).isEmpty();
        assertThat(reminders(mixed.id())).hasSize(2).allSatisfy(n -> {
            assertThat(n.getChallengeId()).isEqualTo(fixed);
            assertThat(n.getTitle()).contains("1개");
        });
    }

    @Test
    @DisplayName("19시 안전망 — 맞춤 발송이 15:50 이면 남고 16:00 이면 빠진다")
    void eveningSafetyNetBoundary() throws Exception {
        Member early = member(uniq("rmp3"));
        personalize(joinedRoom(early.id()), early.id(), 15 * 60 + 50, false);
        Member late = member(uniq("rmp4"));
        personalize(joinedRoom(late.id()), late.id(), 16 * 60, false);

        batch.send(slotTime(ReminderSlot.EVENING));

        assertThat(reminders(early.id())).hasSize(1);
        assertThat(reminders(late.id())).isEmpty();
    }

    @Test
    @DisplayName("홀드아웃 멤버십은 기존과 같이 세 슬롯을 다 받는다")
    void holdoutKeepsFixedSlots() throws Exception {
        Member me = member(uniq("rmp5"));
        personalize(joinedRoom(me.id()), me.id(), 17 * 60, true);

        batch.send(slotTime(ReminderSlot.MORNING));
        batch.send(slotTime(ReminderSlot.NOON));
        batch.send(slotTime(ReminderSlot.EVENING));

        assertThat(reminders(me.id())).hasSize(3);
    }
}
