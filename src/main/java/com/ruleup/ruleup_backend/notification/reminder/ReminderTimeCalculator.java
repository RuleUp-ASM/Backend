package com.ruleup.ruleup_backend.notification.reminder;

import com.ruleup.ruleup_backend.challenge.domain.Challenge;
import com.ruleup.ruleup_backend.challenge.domain.ChallengeMember;
import com.ruleup.ruleup_backend.challenge.service.ChallengeQueryService;
import com.ruleup.ruleup_backend.common.UuidGenerator;
import com.ruleup.ruleup_backend.notification.domain.NotificationType;
import com.ruleup.ruleup_backend.notification.repository.NotificationRepository;
import com.ruleup.ruleup_backend.notification.repository.RoutineReminderTimeRepository;
import com.ruleup.ruleup_backend.verification.domain.VerificationDaily;
import com.ruleup.ruleup_backend.verification.repository.VerificationDailyRepository;
import com.ruleup.ruleup_backend.verification.service.VerificationConfigFactory;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 맞춤 리마인더 대표 시각 계산 — 매일 03:30 KST(노션 「알림 개인화 추가」 테크 스펙 백엔드 4절).
 *
 * <p>오늘 활성인 <b>수동 인증 방</b> 멤버십마다 최근 28일 체크 시각으로 {@link ReminderTimePolicy} 를 돌려
 * {@code routine_reminder_times} 를 upsert 하거나 지운다. 자동 인증 방은 {@code verifiedAt} 이 sync 처리
 * 시각이라 행동 시각이 아니고, 원본 신호는 3일만 남아 소급할 수도 없어 대상이 아니다(2차).
 *
 * <p>00시 판정 배치, 02:00~03:00 점검 창, 03:10 알림 파기 뒤에 돈다. 멤버십 500개 청크마다
 * 자기 트랜잭션이라 중간에 죽어도 이미 계산한 청크는 남는다. 이번 계산에서 손대지 않은 행
 * (수동 방이 아니게 됐거나 멤버십이 끝남)은 <b>끝까지 돈 경우에만</b> 지운다.
 */
@Slf4j
@Component
public class ReminderTimeCalculator {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final int CHUNK = 500;
    private static final List<String> REMINDER_TYPES = List.of(
            NotificationType.ROUTINE_REMINDER.name(), NotificationType.ROUTINE_REMINDER_PERSONAL.name());

    private final ChallengeQueryService challengeQuery;
    private final VerificationConfigFactory configFactory;
    private final VerificationDailyRepository dailyRepository;
    private final NotificationRepository notificationRepository;
    private final RoutineReminderTimeRepository timeRepository;
    private final Clock clock;
    private final ReminderTimeCalculator self;

    public ReminderTimeCalculator(ChallengeQueryService challengeQuery,
                                  VerificationConfigFactory configFactory,
                                  VerificationDailyRepository dailyRepository,
                                  NotificationRepository notificationRepository,
                                  RoutineReminderTimeRepository timeRepository,
                                  Clock clock,
                                  @org.springframework.context.annotation.Lazy ReminderTimeCalculator self) {
        this.challengeQuery = challengeQuery;
        this.configFactory = configFactory;
        this.dailyRepository = dailyRepository;
        this.notificationRepository = notificationRepository;
        this.timeRepository = timeRepository;
        this.clock = clock;
        this.self = self;
    }

    @SchedulerLock(name = "ReminderTimeCalculator.calculateScheduled", lockAtMostFor = "PT1H", lockAtLeastFor = "PT1M")
    @Scheduled(cron = "0 30 3 * * *", zone = "Asia/Seoul")
    public Stats calculateScheduled() {
        return calculate();
    }

    /** 오늘(KST) 기준으로 전부 다시 계산한다. */
    public Stats calculate() {
        long started = System.nanoTime();
        // 밀리초로 자른다 — computed_at 은 DATETIME(3) 이라 MySQL 이 반올림해 저장하고, 그러면 「이번 계산 이전」
        // 비교(removeStale)가 방금 쓴 행을 지울 수 있다.
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MILLIS);
        LocalDate today = LocalDate.ofInstant(now, KST);

        Stats total = Stats.EMPTY;
        UUID after = new UUID(0L, 0L);
        while (true) {
            // 셋업 무관 — 수동 방은 셋업 없이 체크할 수 있다(FailExpectedNoticeJob 의 미체크 알림과 같은 근거).
            List<ChallengeMember> page = challengeQuery.findActiveOnDateAnySetupAfter(today, after, CHUNK);
            if (page.isEmpty()) break;
            total = total.plus(self.calculateChunk(page, today, now));
            after = page.getLast().getId();
            if (page.size() < CHUNK) break;
        }
        int stale = self.removeStale(now);
        total = total.plus(new Stats(0, 0, 0, stale, 0, 0, 0));

        log.info("{\"evt\":\"reminder.time.calc\",\"candidates\":{},\"eligible\":{},\"holdout\":{},\"removed\":{},"
                        + "\"skippedSamples\":{},\"skippedSpread\":{},\"skippedLead\":{},\"elapsedMs\":{}}",
                total.candidates(), total.eligible(), total.holdout(), total.removed(),
                total.skippedSamples(), total.skippedSpread(), total.skippedLead(),
                (System.nanoTime() - started) / 1_000_000);
        return total;
    }

    /** 청크 하나 — 표본·그림자·기존 행을 묶어 읽고 자기 트랜잭션에서 반영한다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Stats calculateChunk(List<ChallengeMember> page, LocalDate today, Instant now) {
        Map<UUID, Challenge> rooms = challengeQuery.findActiveChallenges(
                page.stream().map(ChallengeMember::getChallengeId).distinct().toList());
        List<ChallengeMember> manual = page.stream()
                .filter(m -> {
                    Challenge room = rooms.get(m.getChallengeId());
                    return room != null && configFactory.build(room).isManual();
                })
                .toList();
        if (manual.isEmpty()) return Stats.EMPTY;

        List<UUID> memberIds = manual.stream().map(ChallengeMember::getId).toList();
        List<UUID> userIds = manual.stream().map(ChallengeMember::getUserId).distinct().toList();
        LocalDate from = today.minusDays(ReminderTimePolicy.WINDOW_DAYS);

        Map<UUID, List<Instant>> checks = new HashMap<>();
        for (VerificationDaily d : dailyRepository.findManualChecks(memberIds, from, today)) {
            checks.computeIfAbsent(d.getChallengeMemberId(), k -> new ArrayList<>()).add(d.getVerifiedAt());
        }
        // 그림자 — 창 첫날 00:00 KST 이후 받은 리마인더. 창 첫날 체크도 그 앞 리마인더에 가려질 수 있도록 하루 여유를 둔다.
        Instant shadowFrom = from.minusDays(1).atStartOfDay(KST).toInstant();
        Map<UUID, List<Instant>> reminders = new HashMap<>();
        for (Object[] row : notificationRepository.findCreatedAtByUserIdInAndTypeIn(
                userIds, UuidGenerator.lowerBoundAt(shadowFrom), REMINDER_TYPES)) {
            reminders.computeIfAbsent((UUID) row[0], k -> new ArrayList<>()).add((Instant) row[1]);
        }
        Map<UUID, RoutineReminderTime> existing = new HashMap<>();
        timeRepository.findAllById(memberIds).forEach(t -> existing.put(t.getChallengeMemberId(), t));

        int eligible = 0, holdout = 0, removed = 0, samples = 0, spread = 0, lead = 0;
        List<RoutineReminderTime> upserts = new ArrayList<>();
        for (ChallengeMember member : manual) {
            RoutineReminderTime row = existing.get(member.getId());
            ReminderTimePolicy.Result result = ReminderTimePolicy.decide(
                    checks.getOrDefault(member.getId(), List.of()),
                    reminders.getOrDefault(member.getUserId(), List.of()),
                    row == null ? null : row.getUsualMinute());

            if (result instanceof ReminderTimePolicy.Eligible ok) {
                boolean held = ReminderTimePolicy.holdout(member.getUserId());
                RoutineReminderTime target = (row != null) ? row : RoutineReminderTime.of(member.getId(), member.getUserId());
                target.apply(ok, held, now);
                upserts.add(target);
                eligible++;
                if (held) holdout++;
                continue;
            }
            switch (((ReminderTimePolicy.Skipped) result).reason()) {
                case SAMPLES -> samples++;
                case SPREAD -> spread++;
                case LEAD -> lead++;
            }
            if (row != null) {
                timeRepository.delete(row);
                removed++;
            }
        }
        timeRepository.saveAll(upserts);
        return new Stats(manual.size(), eligible, holdout, removed, samples, spread, lead);
    }

    /** 이번 계산에서 손대지 않은 행을 지운다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int removeStale(Instant runStartedAt) {
        return timeRepository.deleteComputedBefore(runStartedAt);
    }

    /** 계산 결과 집계 — 관측 로그 {@code reminder.time.calc} 의 값. */
    public record Stats(int candidates, int eligible, int holdout, int removed,
                        int skippedSamples, int skippedSpread, int skippedLead) {
        static final Stats EMPTY = new Stats(0, 0, 0, 0, 0, 0, 0);

        Stats plus(Stats o) {
            return new Stats(candidates + o.candidates, eligible + o.eligible, holdout + o.holdout,
                    removed + o.removed, skippedSamples + o.skippedSamples,
                    skippedSpread + o.skippedSpread, skippedLead + o.skippedLead);
        }
    }
}
