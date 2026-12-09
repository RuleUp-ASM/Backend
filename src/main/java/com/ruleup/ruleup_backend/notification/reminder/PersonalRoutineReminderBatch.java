package com.ruleup.ruleup_backend.notification.reminder;

import com.ruleup.ruleup_backend.challenge.domain.ChallengeMember;
import com.ruleup.ruleup_backend.challenge.domain.MemberStatus;
import com.ruleup.ruleup_backend.challenge.repository.ChallengeMemberRepository;
import com.ruleup.ruleup_backend.notification.NotificationEvent;
import com.ruleup.ruleup_backend.notification.domain.NotificationParams;
import com.ruleup.ruleup_backend.notification.domain.NotificationType;
import com.ruleup.ruleup_backend.notification.domain.RoutineLabels;
import com.ruleup.ruleup_backend.notification.repository.RoutineReminderTimeRepository;
import com.ruleup.ruleup_backend.notification.service.NotificationPublisher;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 맞춤 시간 리마인더 — 08:00~20:50 KST 10분 주기(노션 「알림 개인화 추가」 테크 스펙 백엔드 5절).
 *
 * <p>매 tick 에 {@code routine_reminder_times} 에서 <b>발송 시각이 이번 10분에 걸린 행만</b> 인덱스 범위로
 * 읽는다 — 고정 리마인더처럼 활성 멤버십 전체를 훑으면 하루 78회 전체 스캔이 된다. 대상 판정(판정 대상일·
 * 오늘 미체크·대표 방·루틴 이름)은 고정 리마인더와 같은 {@link ReminderTargetResolver} 가 한다.
 *
 * <h4>유저당 tick 당 한 건</h4>
 * {@code dedup_key = ROUTINE_REMINDER_PERSONAL:{user_id}:{date}:P{HHmm}} — 같은 tick 에 걸린 방이 둘이면 한 건으로
 * 묶고, 재실행·멀티 태스크 중복은 이 UNIQUE 가 막는다.
 *
 * <h4>푸시 만료</h4>
 * {@code pushExpiresAt = min(tick + 60분, 오늘 21:00)} — 컨슈머가 밀려 때를 놓친 리마인더는 버린다.
 *
 * <h4>tick 이 빠지면 보충하지 않는다</h4>
 * 배포·재시작으로 tick 이 빠지면 그 tick 대상은 그날 맞춤 리마인더를 못 받는다(오픈 이슈 #11, MVP 안).
 * 16:00 이전 맞춤이면 19시 고정 리마인더가 안전망으로 남는다.
 */
@Slf4j
@Component
public class PersonalRoutineReminderBatch {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final int CHUNK = 500;
    private static final int TICK_MINUTES = 10;
    static final Duration PUSH_TTL = Duration.ofMinutes(60);
    /** 야간 시작 — 이 시각 이후로는 만료시킨다. */
    private static final LocalTime NIGHT_START = LocalTime.of(21, 0);

    private final RoutineReminderTimeRepository timeRepository;
    private final ChallengeMemberRepository memberRepository;
    private final ReminderTargetResolver targetResolver;
    private final NotificationPublisher publisher;
    private final Clock clock;
    private final boolean enabled;
    private final PersonalRoutineReminderBatch self;

    public PersonalRoutineReminderBatch(RoutineReminderTimeRepository timeRepository,
                                        ChallengeMemberRepository memberRepository,
                                        ReminderTargetResolver targetResolver,
                                        NotificationPublisher publisher,
                                        Clock clock,
                                        @Value("${app.notification.personal-reminder.enabled:true}") boolean enabled,
                                        @org.springframework.context.annotation.Lazy PersonalRoutineReminderBatch self) {
        this.timeRepository = timeRepository;
        this.memberRepository = memberRepository;
        this.targetResolver = targetResolver;
        this.publisher = publisher;
        this.clock = clock;
        this.enabled = enabled;
        this.self = self;
    }

    @SchedulerLock(name = "PersonalRoutineReminderBatch.tick", lockAtMostFor = "PT9M", lockAtLeastFor = "PT30S")
    @Scheduled(cron = "0 0/10 8-20 * * *", zone = "Asia/Seoul")
    public int tick() {
        return send(Instant.now(clock));
    }

    /**
     * 한 tick 을 처리한다. 실행 시각을 10분 단위로 내려 예정 tick 으로 본다 — 18:31 에 돌아도 18:30 tick 이다.
     *
     * @return 실제로 적재된 리마인더 수. 재실행이면 {@code dedup_key} 에 막혀 0 이다.
     */
    public int send(Instant now) {
        if (!enabled) return 0;

        ZonedDateTime kst = now.atZone(KST);
        int minute = kst.getHour() * 60 + kst.getMinute();
        int tick = minute - minute % TICK_MINUTES;
        if (tick < ReminderTimePolicy.SEND_FROM || tick > ReminderTimePolicy.SEND_TO) return 0;

        LocalDate today = kst.toLocalDate();
        String tickLabel = String.format("%02d:%02d", tick / 60, tick % 60);

        List<UUID> memberIds = timeRepository.findSendingBetween(tick, tick + TICK_MINUTES).stream()
                .map(RoutineReminderTime::getChallengeMemberId).toList();
        // 행은 하루 한 번 계산이라 그 사이 탈퇴·강퇴·종료가 있을 수 있다 — 멤버십을 다시 읽어 활성만 남긴다.
        List<ChallengeMember> members = memberIds.isEmpty() ? List.of()
                : memberRepository.findAllById(memberIds).stream()
                        .filter(m -> m.getStatus() == MemberStatus.ACTIVE).toList();
        Map<UUID, ReminderTargetResolver.Pending> targets = targetResolver.resolve(members, today);

        int stored = 0;
        if (!targets.isEmpty()) {
            Instant tickAt = today.atStartOfDay(KST).plusMinutes(tick).toInstant();
            Instant nightAt = today.atTime(NIGHT_START).atZone(KST).toInstant();
            Instant expiresAt = tickAt.plus(PUSH_TTL).isBefore(nightAt) ? tickAt.plus(PUSH_TTL) : nightAt;
            String slot = "P" + String.format("%02d%02d", tick / 60, tick % 60);

            List<Map.Entry<UUID, ReminderTargetResolver.Pending>> entries = new ArrayList<>(targets.entrySet());
            for (int from = 0; from < entries.size(); from += CHUNK) {
                stored += self.storeChunk(entries.subList(from, Math.min(from + CHUNK, entries.size())),
                        today, slot, expiresAt);
            }
        }
        log.info("{\"evt\":\"reminder.personal.tick\",\"tick\":\"{}\",\"rows\":{},\"pending\":{},\"published\":{}}",
                tickLabel, memberIds.size(), targets.size(), stored);
        return stored;
    }

    /** 청크 하나를 자기 트랜잭션에서 적재한다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int storeChunk(List<Map.Entry<UUID, ReminderTargetResolver.Pending>> targets, LocalDate date,
                          String slot, Instant expiresAt) {
        return publisher.publishAll(targets.stream()
                .map(entry -> NotificationEvent.forChallenge(entry.getKey(),
                        NotificationType.ROUTINE_REMINDER_PERSONAL,
                        entry.getValue().representative(),
                        Map.of(NotificationParams.CHALLENGE_ID, entry.getValue().representative().toString(),
                                NotificationParams.DATE, date.toString(),
                                NotificationParams.SLOT, slot,
                                NotificationParams.PENDING_COUNT, String.valueOf(entry.getValue().labels().size()),
                                NotificationParams.ROUTINE_SUMMARY, RoutineLabels.summary(entry.getValue().labels())))
                        .withPushExpiresAt(expiresAt))
                .toList()).size();
    }
}
