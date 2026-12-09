package com.ruleup.ruleup_backend.verification;

import com.ruleup.ruleup_backend.common.verification.ScheduleType;
import com.ruleup.ruleup_backend.common.verification.SetupStatus;
import com.ruleup.ruleup_backend.common.verification.VerificationStatus;
import com.ruleup.ruleup_backend.verification.domain.AnchorFillMode;
import com.ruleup.ruleup_backend.verification.domain.GpsConfig;
import com.ruleup.ruleup_backend.verification.domain.GpsMode;
import com.ruleup.ruleup_backend.verification.domain.HealthConfig;
import com.ruleup.ruleup_backend.verification.domain.HealthMetric;
import com.ruleup.ruleup_backend.verification.domain.MethodCombine;
import com.ruleup.ruleup_backend.verification.domain.Polarity;
import com.ruleup.ruleup_backend.verification.domain.ScreenTimeConfig;
import com.ruleup.ruleup_backend.verification.domain.ScreenTimeMode;
import com.ruleup.ruleup_backend.verification.domain.VerificationConfig;
import com.ruleup.ruleup_backend.verification.domain.VerificationMethod;
import com.ruleup.ruleup_backend.verification.domain.WakeConfig;
import com.ruleup.ruleup_backend.verification.dto.DailyProgress;
import com.ruleup.ruleup_backend.verification.service.DailyProgressCalculator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 오늘 하루 진행률(dailyProgress) — 홈 카드 「5,000/10,000보」와 상세 「사용 38분 / 목표 60분」을 그리는 값.
 * 판정 근거(evidence)에서 숫자를 읽으므로, 근거 키와 단위 변환이 맞는지가 핵심이다.
 */
class DailyProgressCalculatorTest {

    private static final Instant EVALUATED = Instant.parse("2026-10-06T12:35:00Z");

    private static VerificationConfig health(HealthMetric metric, String goal) {
        return new VerificationConfig(ScheduleType.FIXED_DAYS, null, MethodCombine.AND,
                List.of(VerificationMethod.HEALTH), null,
                new HealthConfig(metric, new BigDecimal(goal), null, null, List.of(), true, Polarity.ACHIEVEMENT, 2),
                null, null, null, List.of());
    }

    private static VerificationConfig screen(ScreenTimeMode mode, int goalMinutes) {
        return new VerificationConfig(ScheduleType.FIXED_DAYS, null, MethodCombine.AND,
                List.of(VerificationMethod.SCREEN_TIME), null, null,
                new ScreenTimeConfig(mode, mode == ScreenTimeMode.MAX ? Polarity.CONSTRAINT : Polarity.ACHIEVEMENT,
                        List.of("com.instagram.android"), goalMinutes, null, 1),
                null, null, List.of());
    }

    private static VerificationConfig visit(Polarity polarity, int dwellMinutes) {
        GpsConfig gps = new GpsConfig(GpsMode.PRESENCE, AnchorFillMode.MANUAL, null, 1500,
                null, null, 200, dwellMinutes, 5, null, null, polarity, 1, 150, 50, List.of());
        return new VerificationConfig(ScheduleType.FIXED_DAYS, null, MethodCombine.AND,
                List.of(VerificationMethod.GPS_PRESENCE), gps, null, null, null, null, List.of());
    }

    private static DailyProgress inProgress(VerificationConfig config, Map<String, Object> evidence) {
        return DailyProgressCalculator.of(config, SetupStatus.READY, true, VerificationStatus.PENDING, evidence, EVALUATED);
    }

    @Test
    @DisplayName("걸음 — 근거의 value·goal 을 그대로, 측정 시각은 KST 로 내린다")
    void steps() {
        DailyProgress p = inProgress(health(HealthMetric.STEPS, "10000"),
                Map.of("value", 5000.0, "goal", 10000.0, "measuredAt", "2026-10-06T04:30:00Z"));

        assertThat(p).isEqualTo(new DailyProgress("STEPS", "STEP", "AT_LEAST", 5000, 10000, 50,
                "2026-10-06T13:30:00+09:00"));
    }

    @Test
    @DisplayName("거리 — km 근거를 미터로 바꿔 내린다")
    void distanceInMeters() {
        DailyProgress p = inProgress(health(HealthMetric.DISTANCE, "3"),
                Map.of("value", 1.25, "goal", 3.0, "measuredAt", "2026-10-06T04:30:00Z"));

        assertThat(p.metric()).isEqualTo("DISTANCE");
        assertThat(p.unit()).isEqualTo("METER");
        assertThat(p.current()).isEqualTo(1250);
        assertThat(p.target()).isEqualTo(3000);
        assertThat(p.rate()).isEqualTo(41);
    }

    @Test
    @DisplayName("앱 최대 사용 — AT_MOST, 한도를 넘겨도 rate 는 100 에서 멈춘다")
    void usageLimit() {
        DailyProgress under = inProgress(screen(ScreenTimeMode.MAX, 60),
                Map.of("usageMinutes", 38, "goalMinutes", 60));
        DailyProgress over = inProgress(screen(ScreenTimeMode.MAX, 60),
                Map.of("usageMinutes", 95, "goalMinutes", 60));

        assertThat(under.goalType()).isEqualTo("AT_MOST");
        assertThat(under.metric()).isEqualTo("USAGE_TIME");
        assertThat(under.rate()).isEqualTo(63);
        assertThat(over.current()).isEqualTo(95);
        assertThat(over.rate()).isEqualTo(100);
    }

    @Test
    @DisplayName("앱 최소 사용·장소 체류 — AT_LEAST, 분 단위")
    void usageMinimumAndStay() {
        DailyProgress usage = inProgress(screen(ScreenTimeMode.MIN, 20), Map.of("usageMinutes", 3, "goalMinutes", 20));
        DailyProgress stay = inProgress(visit(Polarity.ACHIEVEMENT, 60), Map.of("dwellMinutes", 42, "goalMinutes", 60));

        assertThat(usage).extracting(DailyProgress::goalType, DailyProgress::current, DailyProgress::target)
                .containsExactly("AT_LEAST", 3, 20);
        assertThat(stay).extracting(DailyProgress::metric, DailyProgress::unit, DailyProgress::rate)
                .containsExactly("STAY_TIME", "MINUTE", 70);
    }

    @Test
    @DisplayName("rate 는 내림이다 — 100 은 실제로 채웠을 때만 나온다")
    void rateFloors() {
        DailyProgress p = inProgress(health(HealthMetric.STEPS, "10000"), Map.of("value", 9999.0, "goal", 10000.0));

        assertThat(p.rate()).isEqualTo(99);
    }

    @Test
    @DisplayName("오늘 신호가 없으면 current 0, measuredAt null — 목표는 설정값")
    void noSignalYet() {
        DailyProgress none = inProgress(health(HealthMetric.STEPS, "6000"), null);
        DailyProgress permissionOnly = inProgress(health(HealthMetric.STEPS, "6000"),
                Map.of("pendingReason", "PERMISSION_MISSING"));

        assertThat(none).isEqualTo(new DailyProgress("STEPS", "STEP", "AT_LEAST", 0, 6000, 0, null));
        assertThat(permissionOnly).isEqualTo(none);
    }

    @Test
    @DisplayName("측정 시각이 없는 옛 근거는 평가 시각으로 대신한다 — null 이면 앱이 「신호 없음」으로 읽는다")
    void legacyEvidenceFallsBackToEvaluatedAt() {
        DailyProgress p = inProgress(health(HealthMetric.STEPS, "6000"), Map.of("value", 100.0, "goal", 6000.0));

        assertThat(p.measuredAt()).isEqualTo("2026-10-06T21:35:00+09:00");
    }

    @Test
    @DisplayName("판정 근거의 목표가 설정값보다 앞선다 — 판정이 실제로 비교한 값이다")
    void evidenceGoalWins() {
        DailyProgress p = inProgress(health(HealthMetric.STEPS, "8000"), Map.of("value", 5000.0, "goal", 10000.0));

        assertThat(p.target()).isEqualTo(10000);
    }

    @Test
    @DisplayName("확정된 날은 대상일 여부와 상관없이 판정 당시 값을 보여 준다")
    void terminalDayKeepsFrozenValue() {
        DailyProgress p = DailyProgressCalculator.of(health(HealthMetric.STEPS, "10000"), SetupStatus.READY,
                false, VerificationStatus.SUCCESS, Map.of("value", 10200.0, "goal", 10000.0), EVALUATED);

        assertThat(p.current()).isEqualTo(10200);
        assertThat(p.rate()).isEqualTo(100);
    }

    @Test
    @DisplayName("null — 쌓이는 양이 없는 루틴·한도 0 금지형·장소 피하기·운동 시간")
    void nullForNonAccumulatingRoutines() {
        VerificationConfig wake = new VerificationConfig(ScheduleType.FIXED_DAYS, null, MethodCombine.AND,
                List.of(VerificationMethod.WAKE), null, null, null,
                new WakeConfig("07:00", 60, 30, 10, List.of(), Polarity.ACHIEVEMENT, 1), null, List.of());
        VerificationConfig selfCheck = new VerificationConfig(ScheduleType.FIXED_DAYS, null, MethodCombine.AND,
                List.of(VerificationMethod.SELF_CHECK), null, null, null, null, null, List.of());

        assertThat(inProgress(wake, Map.of("value", 3.0, "goal", 10.0))).isNull();
        assertThat(inProgress(selfCheck, null)).isNull();
        assertThat(inProgress(screen(ScreenTimeMode.MAX, 0), Map.of("usageMinutes", 0, "goalMinutes", 0))).isNull();
        assertThat(inProgress(visit(Polarity.CONSTRAINT, 0), Map.of("dwellMinutes", 0))).isNull();
        assertThat(inProgress(health(HealthMetric.EXERCISE_DURATION, "30"), Map.of("value", 10.0))).isNull();
    }

    @Test
    @DisplayName("null — 오늘 대상 아님·셋업 전")
    void nullWhenNotTargetOrBeforeSetup() {
        VerificationConfig steps = health(HealthMetric.STEPS, "10000");

        assertThat(DailyProgressCalculator.of(steps, SetupStatus.READY, false, null, null, null)).isNull();
        assertThat(DailyProgressCalculator.of(steps, SetupStatus.READY, true, VerificationStatus.NOT_TARGET, null, null))
                .isNull();
        assertThat(DailyProgressCalculator.of(steps, SetupStatus.PENDING_SETUP, true, null, null, null)).isNull();
    }
}
