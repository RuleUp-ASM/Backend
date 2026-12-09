package com.ruleup.ruleup_backend.notification.reminder;

import com.ruleup.ruleup_backend.challenge.domain.ChallengeMember;
import com.ruleup.ruleup_backend.challenge.service.ChallengeQueryService;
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

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 루틴 리마인더 — 08:00 · 12:00 · 19:00 KST.
 *
 * <h4>유저당 슬롯당 한 건</h4>
 * {@code dedup_key = ROUTINE_REMINDER:{user_id}:{date}:{slot}} 에 챌린지가 없다. 스펙의 규모
 * 산정(2만 명 × 3슬롯 = <b>일 최대 6만 건</b>)이 이 모양을 전제한다 — 방마다 보내면 18만이 된다.
 * 그래서 여러 방에 미인증 루틴이 있으면 한 건으로 묶고, 딥링크는 그중 한 방을 가리킨다
 * (공통 8절이 「홈 오늘 탭이 아니라 방으로」를 요구하므로 방을 가리켜야 한다).
 *
 * <p>대상·대표 방·남은 루틴 이름은 {@link ReminderTargetResolver} 가 정한다 — 맞춤 리마인더와 같은 근거다.
 *
 * <h4>맞춤 시간 리마인더를 받는 멤버십은 뺀다</h4>
 * {@code routine_reminder_times} 에 행이 있고 대조군이 아닌 멤버십은 {@link PersonalRoutineReminderBatch} 가 평소
 * 시각 30분 전에 따로 알린다. 08·12시에서는 빼고, 19시에는 맞춤 시각이 16:00 이전일 때만 안전망으로 남긴다 —
 * 16:00 이후 맞춤은 이미 저녁 리마인더 역할이다(오픈 이슈 #3). 맞춤 적용 루틴의 하루 리마인더는 맞춤 1회 + 19시 0~1회다.
 *
 * <h4>슬롯 + 60분이 지나면 푸시를 버린다</h4>
 * 19시 리마인더가 컨슈머 지연으로 21시를 넘기면 야간 보류에 걸려 다음 날 08:00 에 어제 루틴을 알리게 된다.
 * 그래서 {@code pushExpiresAt} 을 실어 만료 게이트가 버리게 한다(알림 센터 적재는 그대로).
 */
@Slf4j
@Component
public class RoutineReminderBatch {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 한 번에 훑을 멤버십 수. 2만 명 × 3방 = 6만이라 넉넉히 잡는다. */
    private static final int SCAN_LIMIT = 200_000;

    /** 한 트랜잭션에 담는 적재 수. */
    private static final int CHUNK = 500;

    /** 슬롯 시각 이후 푸시가 유효한 시간. */
    static final Duration PUSH_TTL = Duration.ofMinutes(60);

    /** 이 시각(16:00) 이후 맞춤 발송이면 19시 안전망에서도 뺀다. */
    static final int EVENING_SAFETY_NET_BEFORE = 16 * 60;

    /** 맞춤 행 묶음 조회의 IN 목록 크기. */
    private static final int USER_BATCH = 1_000;

    private final ChallengeQueryService challengeQueryService;
    private final ReminderTargetResolver targetResolver;
    private final RoutineReminderTimeRepository timeRepository;
    private final NotificationPublisher publisher;
    private final boolean personalEnabled;
    private final RoutineReminderBatch self;

    public RoutineReminderBatch(ChallengeQueryService challengeQueryService,
                                ReminderTargetResolver targetResolver,
                                RoutineReminderTimeRepository timeRepository,
                                NotificationPublisher publisher,
                                @Value("${app.notification.personal-reminder.enabled:true}") boolean personalEnabled,
                                @org.springframework.context.annotation.Lazy RoutineReminderBatch self) {
        this.challengeQueryService = challengeQueryService;
        this.targetResolver = targetResolver;
        this.timeRepository = timeRepository;
        this.publisher = publisher;
        this.personalEnabled = personalEnabled;
        this.self = self;
    }

    @SchedulerLock(name = "RoutineReminderBatch.sendScheduled", lockAtMostFor = "PT1H", lockAtLeastFor = "PT1M")
    @Scheduled(cron = "0 0 8,12,19 * * *", zone = "Asia/Seoul")
    public int sendScheduled() {
        return send(Instant.now());
    }

    /**
     * 한 슬롯을 처리한다.
     *
     * @return 실제로 적재된 리마인더 수. 재실행이면 {@code dedup_key} 에 막혀 0 이다.
     */
    public int send(Instant now) {
        LocalDate today = LocalDate.now(KST);
        ReminderSlot slot = ReminderSlot.at(now);

        List<ChallengeMember> members = challengeQueryService.findActiveOnDate(today, SCAN_LIMIT);
        if (personalEnabled) members = withoutPersonal(members, slot);
        Map<UUID, ReminderTargetResolver.Pending> targets = targetResolver.resolve(members, today);
        if (targets.isEmpty()) {
            log.info("루틴 리마인더 {} — 대상 없음", slot);
            return 0;
        }

        Instant expiresAt = today.atTime(slot.hour(), 0).atZone(KST).toInstant().plus(PUSH_TTL);
        int stored = 0;
        List<Map.Entry<UUID, ReminderTargetResolver.Pending>> entries = new ArrayList<>(targets.entrySet());
        for (int from = 0; from < entries.size(); from += CHUNK) {
            stored += self.storeChunk(
                    entries.subList(from, Math.min(from + CHUNK, entries.size())), today, slot, expiresAt);
        }
        log.info("루틴 리마인더 {} — 대상 {}명, 적재 {}건", slot, targets.size(), stored);
        return stored;
    }

    /**
     * 맞춤 시간 리마인더가 맡는 멤버십을 뺀다. MORNING·NOON 은 맞춤 행이 있으면, EVENING 은 맞춤 발송이
     * 16:00 이후면 뺀다. 대조군 행은 조회에서 이미 빠지므로 기존과 같이 고정 슬롯을 받는다.
     */
    private List<ChallengeMember> withoutPersonal(List<ChallengeMember> members, ReminderSlot slot) {
        if (members.isEmpty()) return members;
        List<UUID> userIds = members.stream().map(ChallengeMember::getUserId).distinct().toList();
        Map<UUID, Integer> remindAt = new HashMap<>();
        for (int from = 0; from < userIds.size(); from += USER_BATCH) {
            timeRepository.findSendingByUserIdIn(userIds.subList(from, Math.min(from + USER_BATCH, userIds.size())))
                    .forEach(t -> remindAt.put(t.getChallengeMemberId(), t.getRemindMinute()));
        }
        if (remindAt.isEmpty()) return members;
        return members.stream().filter(m -> {
            Integer remind = remindAt.get(m.getId());
            if (remind == null) return true;
            return slot == ReminderSlot.EVENING && remind < EVENING_SAFETY_NET_BEFORE;
        }).toList();
    }

    /** 청크 하나를 자기 트랜잭션에서 적재한다. 중단돼도 이미 커밋된 청크는 남는다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int storeChunk(List<Map.Entry<UUID, ReminderTargetResolver.Pending>> targets, LocalDate date,
                          ReminderSlot slot, Instant expiresAt) {
        return publisher.publishAll(targets.stream()
                .map(entry -> NotificationEvent.forChallenge(entry.getKey(),
                        NotificationType.ROUTINE_REMINDER,
                        entry.getValue().representative(),
                        Map.of(NotificationParams.CHALLENGE_ID, entry.getValue().representative().toString(),
                                NotificationParams.DATE, date.toString(),
                                NotificationParams.SLOT, slot.name(),
                                NotificationParams.PENDING_COUNT, String.valueOf(entry.getValue().labels().size()),
                                NotificationParams.ROUTINE_SUMMARY, RoutineLabels.summary(entry.getValue().labels())))
                        .withPushExpiresAt(expiresAt))
                .toList()).size();
    }
}
