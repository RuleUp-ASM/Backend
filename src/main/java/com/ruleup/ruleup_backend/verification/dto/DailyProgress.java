package com.ruleup.ruleup_backend.verification.dto;

/**
 * <b>오늘 하루</b> 진행률 — 홈 카드의 「5,000/10,000보」·「3/20분」과 챌린지 상세 「오늘 내 인증」 카드의
 * 「사용 38분 / 목표 60분」 + 진행 막대를 그리는 값이다.
 *
 * <p>{@code GET /verifications/progress} 의 {@code challenges[].dailyProgress} 와
 * {@code GET /challenges/{id}/verifications/today} 의 {@code dailyProgress} 가 <b>같은 구조·같은 값</b>이다 —
 * 두 화면 숫자가 어긋나지 않게 한 계산({@code DailyProgressCalculator})에서 나온다.
 *
 * <p>챌린지 전체 기간 진행률({@code progressRate})과는 다른 값이다. 하루에 쌓이는 양이 없는 루틴
 * (기상·수면·직접 체크·장소 피하기·한도 0 금지형), 오늘 대상이 아닌 날, 셋업 전에는 필드 자체가 null 이다.
 *
 * @param metric     무엇을 세는지 — {@code STEPS} / {@code DISTANCE} / {@code USAGE_TIME} / {@code STAY_TIME}
 * @param unit       current·target 의 단위 — {@code STEP} / {@code METER} / {@code MINUTE}. 거리는 미터로 내린다
 * @param goalType   {@code AT_LEAST}(목표 이상이면 성공) / {@code AT_MOST}(한도 이하면 성공)
 * @param current    오늘 지금까지 쌓인 양. 판정에 쓰는 값과 같은 기준이다
 * @param target     하루 목표 또는 한도. 1 이상
 * @param rate       0~100. current ÷ target × 100 을 내림, 상한 100. 완료 표시는 이 값이 아니라 상태값으로 한다
 * @param measuredAt current 에 반영된 가장 늦은 측정 시각(ISO-8601 KST). 오늘 받은 신호가 없으면 null 이고 current 는 0
 */
public record DailyProgress(
        String metric,
        String unit,
        String goalType,
        int current,
        int target,
        int rate,
        String measuredAt
) {}
