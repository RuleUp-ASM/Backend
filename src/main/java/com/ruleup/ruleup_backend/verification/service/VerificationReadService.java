package com.ruleup.ruleup_backend.verification.service;

import com.ruleup.ruleup_backend.challenge.domain.Challenge;
import com.ruleup.ruleup_backend.challenge.domain.ChallengeStatus;
import com.ruleup.ruleup_backend.challenge.domain.ChallengeMember;
import com.ruleup.ruleup_backend.challenge.service.ChallengeQueryService;
import com.ruleup.ruleup_backend.common.error.BusinessException;
import com.ruleup.ruleup_backend.common.error.ErrorCode;
import com.ruleup.ruleup_backend.common.verification.VerificationStatus;
import com.ruleup.ruleup_backend.verification.domain.Polarity;
import com.ruleup.ruleup_backend.verification.domain.VerificationConfig;
import com.ruleup.ruleup_backend.verification.domain.VerificationPolarity;
import com.ruleup.ruleup_backend.verification.domain.VerificationDaily;
import com.ruleup.ruleup_backend.verification.domain.VerificationMethodResult;
import com.ruleup.ruleup_backend.verification.dto.ChallengeProgress;
import com.ruleup.ruleup_backend.verification.dto.DailyProgress;
import com.ruleup.ruleup_backend.verification.dto.TodayVerificationResponse;
import com.ruleup.ruleup_backend.verification.repository.AppealRepository;
import com.ruleup.ruleup_backend.verification.repository.VerificationDailyRepository;
import com.ruleup.ruleup_backend.verification.repository.VerificationMethodResultRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.Set;
import java.util.UUID;

/**
 * 인증 읽기 API — 진행률 일괄 조회와 "오늘 인증 결과" 조회.
 *
 * <p>오늘 인증 결과는 챌린지 상세의 "오늘 인증" 카드 + 판정 결과 모달을 함께 채운다.
 * 미확인 판정({@code unacknowledgedResult})이 실려 있으면 클라가 모달을 띄우고 ack 를 호출한다.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class VerificationReadService {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter ISO_OFFSET = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private final ChallengeQueryService challengeQuery;
    private final com.ruleup.ruleup_backend.challenge.view.ChallengeMasking masking;
    private final com.ruleup.ruleup_backend.challenge.view.ReportedChallengeLabels reportedLabels;
    private final VerificationDailyRepository dailyRepo;
    private final FailureExplainer failureExplainer;
    private final AppealRepository appealRepo;
    private final VerificationConfigFactory configFactory;
    private final StreakService streakService;
    private final VerificationMethodResultRepository methodResultRepo;

    // ===== GET /api/v1/verifications/progress — 진행률 일괄 =====

    /**
     * 내 챌린지 진행률.
     *
     * <p>{@code ACTIVE} 는 <b>지금 진행 중인 방</b>이다. 그런데 방이 끝나도 멤버십은 ACTIVE 로
     * 남는다 — 종료 배치는 방의 상태 축만 마감하고 멤버를 건드리지 않는다(완주율·최종 랭킹이
     * 멤버 행을 그대로 읽어야 하기 때문이다). 그래서 멤버십만 보고 거르면 <b>끝난 방이 홈의
     * 진행률 목록에 계속 남는다</b>.
     *
     * <p>{@code findActiveChallenge} 는 이름과 달리 소프트 삭제만 거른다. 그 이름을 믿고 한 번 더
     * 거르지 않은 것이 이 버그였다.
     */
    public List<ChallengeProgress> progress(UUID userId, String statusFilter) {
        boolean all = "ALL".equalsIgnoreCase(statusFilter);
        List<ChallengeMember> members = all
                ? challengeQuery.findAllMemberships(userId)
                : challengeQuery.findActiveMemberships(userId);
        LocalDate today = LocalDate.now(KST);
        // 목록이라 차단 집합을 한 번만 읽는다 — 항목마다 물으면 화면 한 장에 왕복이 수십 번이다.
        Set<UUID> masked = masking.maskedFor(userId);
        TodayRows todayRows = todayRows(userId, today);
        List<ChallengeProgress> out = new ArrayList<>();
        for (ChallengeMember m : members) {
            Challenge ch = challengeQuery.findActiveChallenge(m.getChallengeId()).orElse(null);
            if (ch == null) continue;
            // 시작 전(UPCOMING)은 남긴다 — 곧 시작할 방도 「내 챌린지」에 보여야 한다.
            if (!all && ch.getStatus() == ChallengeStatus.COMPLETED) continue;
            out.add(toProgress(m, ch, configFactory.build(ch), today,
                    masked.contains(ch.getId()), ch.isOwner(userId), todayRows));
        }
        return out;
    }

    // ===== GET /api/v1/challenges/{challengeId}/verifications/today =====
    public TodayVerificationResponse today(UUID userId, UUID challengeId) {
        Challenge ch = challengeQuery.findActiveChallenge(challengeId)
                .orElseThrow(() -> new BusinessException(ErrorCode.CHALLENGE_NOT_FOUND));
        ChallengeMember member = challengeQuery.findMembership(challengeId, userId).orElse(null);
        if (member == null || !member.isActive()) {
            throw new BusinessException(ErrorCode.NOT_CHALLENGE_MEMBER);
        }

        VerificationConfig config = configFactory.build(ch);
        LocalDate today = LocalDate.now(KST);
        Instant now = Instant.now();
        VerificationDaily daily = dailyRepo
                .findByChallengeMemberIdAndTargetDate(member.getId(), today).orElse(null);

        Polarity polarity = VerificationPolarity.of(config);
        boolean isTarget = isTodayTarget(config, ch, member, today);
        String status = todayStatus(isTarget, daily, today, polarity, now);
        // 실패 확정과 실패 예정 모두 실패 사유·이의 안내를 실어 준다 —
        // 이의는 확정 전에 받으므로 실패 예정 구간이 실제 신청 창이다.
        boolean failing = TodayStatusView.FAILED.equals(status)
                || TodayStatusView.FAIL_EXPECTED.equals(status);

        // 실패 사유·판정 근거는 실패(예정)일 때만 만든다 — 조회 한 번이 더 필요해서
        // 진행중 카드에는 붙이지 않는다.
        Failure failure = (failing && daily != null) ? failureOf(daily, config) : Failure.NONE;

        return new TodayVerificationResponse(
                (daily != null) ? daily.getId().toString() : null,
                today.toString(),
                status,
                TodayStatusView.NOT_TARGET.equals(status) ? null : windowLabel(config),
                failure.gapReason(),
                (daily != null) ? formatKst(daily.getVerifiedAt()) : null,
                failure.reasonCode(),
                failure.summary(),
                streakService.around(member.getId(), today),
                unacknowledged(daily),
                failing ? appeal(member, daily, polarity, now) : null,
                dailyProgress(config, member, isTarget, daily, methodResultOf(daily, config)));
    }

    // ===== 오늘 하루 진행률 =====

    /**
     * 오늘 하루 진행률 — 홈 목록과 상세가 같은 함수({@link DailyProgressCalculator})로 만든다.
     * 숫자는 주 방식의 판정 근거에서 읽는다.
     */
    private DailyProgress dailyProgress(VerificationConfig config, ChallengeMember member, boolean isTarget,
                                        VerificationDaily daily, VerificationMethodResult result) {
        return DailyProgressCalculator.of(config, member.getSetupStatus(), isTarget,
                (daily != null) ? daily.getStatus() : null,
                (result != null) ? result.getEvidence() : null,
                (result != null) ? result.getLastEvaluatedAt() : null);
    }

    private VerificationMethodResult methodResultOf(VerificationDaily daily, VerificationConfig config) {
        if (daily == null || config.primaryMethod() == null) return null;
        return methodResultRepo.findByVerificationDailyIdAndMethod(daily.getId(), config.primaryMethod().name())
                .orElse(null);
    }

    /**
     * 유저의 오늘 판정 행과 그 방식 행 — 목록이라 두 번의 조회로 한꺼번에 읽는다.
     * 방식 행은 판정 하나에 방식마다 한 줄이라, 주 방식은 항목마다 고른다.
     */
    private TodayRows todayRows(UUID userId, LocalDate today) {
        List<VerificationDaily> dailies = dailyRepo.findByUserIdAndTargetDate(userId, today);
        if (dailies.isEmpty()) return TodayRows.EMPTY;
        Map<UUID, VerificationDaily> byMember = dailies.stream()
                .collect(Collectors.toMap(VerificationDaily::getChallengeMemberId, Function.identity(), (a, b) -> a));
        Map<UUID, List<VerificationMethodResult>> results = methodResultRepo
                .findByVerificationDailyIdIn(dailies.stream().map(VerificationDaily::getId).toList())
                .stream().collect(Collectors.groupingBy(VerificationMethodResult::getVerificationDailyId));
        return new TodayRows(byMember, results);
    }

    private record TodayRows(Map<UUID, VerificationDaily> dailyByMember,
                             Map<UUID, List<VerificationMethodResult>> resultsByDaily) {
        static final TodayRows EMPTY = new TodayRows(Map.of(), Map.of());

        VerificationDaily daily(UUID memberId) { return dailyByMember.get(memberId); }

        VerificationMethodResult result(VerificationDaily daily, VerificationConfig config) {
            if (daily == null || config.primaryMethod() == null) return null;
            String method = config.primaryMethod().name();
            return resultsByDaily.getOrDefault(daily.getId(), List.of()).stream()
                    .filter(r -> method.equals(r.getMethod())).findFirst().orElse(null);
        }
    }

    /** 실패 설명 — 확정된 실패는 판정 당시 스냅샷, 실패 예정은 지금 신호로 계산한다({@link FailureExplainer}). */
    private Failure failureOf(VerificationDaily daily, VerificationConfig config) {
        FailureExplainer.Explanation e = failureExplainer.explain(daily, config);
        return new Failure(e.reasonCode(), e.gapReason(), e.summary());
    }

    /** 실패(예정) 한 건의 설명 세 값. 진행중이면 전부 null 이다. */
    private record Failure(String reasonCode, String gapReason, String summary) {
        static final Failure NONE = new Failure(null, null, null);
    }

    // ===== 조립 헬퍼 =====

    /**
     * 오늘 상태. <b>이미 난 판정이 대상일 여부보다 앞선다</b> — 방 상세가 저장된 today_status 를
     * 먼저 보는 것과 같은 순서다. 뒤집으면 방금 체크해서 그 주 몫이 찬 순간 「오늘은 아니다」가
     * 방금의 성공을 덮어, 두 화면이 또 갈린다. 판정이 없는 날에만 대상일을 묻는다.
     */
    private String todayStatus(boolean isTarget, VerificationDaily daily, LocalDate today,
                               Polarity polarity, Instant now) {
        if (daily != null && daily.isTerminal()) {
            return TodayStatusView.of(daily.getStatus(), today, daily.getFailureReason(), polarity, now);
        }
        if (!isTarget) return TodayStatusView.NOT_TARGET;
        if (daily == null) return TodayStatusView.IN_PROGRESS;
        return TodayStatusView.of(daily.getStatus(), today, daily.getFailureReason(), polarity, now);
    }

    /** 인증 창 표시 문구 — 자동은 시간대, 수동은 "자정 마감". 시간 제약이 없으면 null. */
    private String windowLabel(VerificationConfig config) {
        if (config.isManual()) return "자정 마감";
        if (config.primaryMethod() == null) return null;
        return switch (config.primaryMethod()) {
            case GPS_PRESENCE -> (config.gps() != null) ? config.gps().timeWindow() : null;
            case SCREEN_TIME -> (config.screenTime() != null) ? config.screenTime().timeWindow() : null;
            case WAKE -> (config.wake() != null && config.wake().beforeTime() != null)
                    ? around(config.wake().beforeTime(), config.wake().leadMinutes(), config.wake().graceMinutes()) : null;
            case SLEEP -> (config.sleep() != null && config.sleep().bedtimeBefore() != null)
                    ? around(config.sleep().bedtimeBefore(), config.sleep().bedtimeLeadMinutes(),
                            config.sleep().bedtimeGraceMinutes()) : null;
            default -> null;
        };
    }

    /** 목표 시각 앞뒤 창 「06:00~07:30」 — 판정기가 보는 창과 같은 값으로 만든다. */
    private static String around(String hhmm, int leadMinutes, int graceMinutes) {
        java.time.LocalTime t = java.time.LocalTime.parse(hhmm);
        return t.minusMinutes(Math.max(leadMinutes, 0)) + "~" + t.plusMinutes(Math.max(graceMinutes, 0));
    }

    /** 아직 확인하지 않은 종결 판정 — 클라는 이게 있으면 결과 모달을 띄우고 ack 를 호출한다. */
    private TodayVerificationResponse.UnacknowledgedResult unacknowledged(VerificationDaily daily) {
        if (daily == null || !daily.hasUnacknowledgedResult()) return null;
        return new TodayVerificationResponse.UnacknowledgedResult(
                daily.getId().toString(),
                daily.getStatus() == VerificationStatus.SUCCESS ? "DONE" : "FAILED");
    }

    /**
     * 이의 신청 가능 여부와 기한. 기한은 확정 시각과 같은 <b>귀속일 이틀 뒤 00:00 KST</b>로 고정된
     * 자정 경계다(인증 정책 §5.2) — 확정 시각 기준 상대 24시간이 아니다.
     * 이의는 확정 <b>전에</b> 받으므로, 유예 하루 동안의 "실패 예정" 구간이 실제 신청 창이다.
     * 횟수 한도는 없고, 솔로·그룹을 가리지 않는다 — 자동 판정이 틀리는 건 어느 쪽에서나 같다.
     */
    private TodayVerificationResponse.Appeal appeal(ChallengeMember member, VerificationDaily daily,
                                                    Polarity polarity, Instant now) {
        if (daily == null || daily.getAppealClosesAt() == null) return null;
        boolean alreadyFiled = appealRepo.existsByVerificationDailyId(daily.getId());
        return new TodayVerificationResponse.Appeal(
                ZonedDateTime.ofInstant(daily.getAppealClosesAt(), KST).format(ISO_OFFSET),
                !alreadyFiled && daily.isAppealable(polarity, now));
    }

    private ChallengeProgress toProgress(ChallengeMember m, Challenge ch, VerificationConfig config,
                                         LocalDate today, boolean masked, boolean viewerIsOwner,
                                         TodayRows todayRows) {
        boolean freq = config.isFrequency();
        boolean todayTarget = isTodayTarget(config, ch, m, today);
        VerificationDaily daily = todayRows.daily(m.getId());
        int remaining = freq
                ? Math.max(m.getTargetDays() - m.getSuccessDays(), 0)
                : Math.max(m.getTargetDays() - m.getSuccessDays() - m.getFailDays(), 0);
        return new ChallengeProgress(
                ch.getId().toString(),
                com.ruleup.ruleup_backend.challenge.view.ChallengeView.of(ch, viewerIsOwner, masked, reportedLabels).title(),
                ch.getCategory(), ch.getParticipationType().name(),
                ch.getStatus().name(), m.getScheduleType().name(), m.getProgressRate(),
                m.getSuccessDays(), m.getTargetDays(), remaining,
                todayTarget,
                m.getTodayStatus() != null ? m.getTodayStatus().name() : null,
                dailyProgress(config, m, todayTarget, daily, todayRows.result(daily, config)),
                m.getSetupStatus() != null ? m.getSetupStatus().name() : null,
                freq ? toPeriod(ch, m) : null,
                (m.getLastSyncedAt() != null) ? m.getLastSyncedAt().toString() : null);
    }

    /**
     * 오늘이 대상일인가 — 판단은 {@link VerificationTargetDays} 하나만 한다.
     *
     * <p>여기에 같은 규칙을 다시 적어 두었더니 챌린지 기간(시작·종료) 검사가 빠져 있었고,
     * 그래서 시작 전·종료 후 방에서도 이 API 만 「할 차례」라고 답했다(QA VER-03).
     */
    private boolean isTodayTarget(VerificationConfig config, Challenge ch, ChallengeMember m, LocalDate today) {
        return VerificationTargetDays.of(config, ch, m, today) == VerificationTargetDays.Disposition.EVALUATE;
    }

    /**
     * 주기 진행 표시. 목표는 판정과 같은 {@link VerificationTargetDays#periodNeed} — 잘린 주기(진행 중 입장의
     * 첫 주기·마지막 부분 주기)에서 N 을 그대로 보여주면 몫을 채워 더 인증할 수 없는데 「6회 남음」이 된다.
     */
    private ChallengeProgress.Period toPeriod(Challenge ch, ChallengeMember m) {
        Integer target = (m.getCurPeriodStart() != null && m.getCurPeriodEnd() != null && m.getPeriodTarget() != null)
                ? Integer.valueOf(VerificationTargetDays.periodNeed(ch, m, m.getCurPeriodStart(), m.getCurPeriodEnd()))
                : m.getPeriodTarget();
        Integer completed = m.getCurPeriodCompleted();
        Integer remaining = (target != null && completed != null) ? Math.max(target - completed, 0) : null;
        return new ChallengeProgress.Period(
                m.getPeriodUnit() != null ? m.getPeriodUnit().name() : null,
                target, completed, remaining,
                m.getCurPeriodEnd() != null ? m.getCurPeriodEnd().toString() : null);
    }

    private String formatKst(Instant instant) {
        return (instant != null) ? ZonedDateTime.ofInstant(instant, KST).format(ISO_OFFSET) : null;
    }
}
