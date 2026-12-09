package com.ruleup.ruleup_backend.verification.dto;

import java.math.BigDecimal;

/**
 * §3.2 진행률 항목(챌린지별). 빈도형은 (완료/필요/남은)을 횟수로 해석.
 * {@code progressRate} 는 챌린지 전체 기간, {@code dailyProgress} 는 오늘 하루 기준이다 — 다른 값이다.
 */
public record ChallengeProgress(
        String challengeId,
        String title,
        String category,
        String participationType,
        String status,
        String scheduleType,
        BigDecimal progressRate,
        int successDays,
        int targetDays,
        int remainingDays,
        boolean todayTarget,
        String todayStatus,
        DailyProgress dailyProgress, // 오늘 하루 진행률 — 쌓이는 양이 없는 루틴·비대상·셋업 전이면 null
        String setupStatus,     // PENDING_SETUP / READY (§11.2 최초 진입 셋업 노출용)
        Period period,          // 빈도형만, 아니면 null
        String lastSyncedAt
) {
    /** 빈도형 주기 정보. */
    public record Period(String unit, Integer target, Integer completed, Integer remaining, String endsAt) {}
}
