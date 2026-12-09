package com.ruleup.ruleup_backend.verification.service;

import com.ruleup.ruleup_backend.common.verification.SetupStatus;
import com.ruleup.ruleup_backend.common.verification.VerificationStatus;
import com.ruleup.ruleup_backend.verification.domain.GpsConfig;
import com.ruleup.ruleup_backend.verification.domain.HealthConfig;
import com.ruleup.ruleup_backend.verification.domain.HealthMetric;
import com.ruleup.ruleup_backend.verification.domain.Polarity;
import com.ruleup.ruleup_backend.verification.domain.ScreenTimeConfig;
import com.ruleup.ruleup_backend.verification.domain.ScreenTimeMode;
import com.ruleup.ruleup_backend.verification.domain.VerificationConfig;
import com.ruleup.ruleup_backend.verification.domain.VerificationMethod;
import com.ruleup.ruleup_backend.verification.domain.VerificationPolarity;
import com.ruleup.ruleup_backend.verification.dto.DailyProgress;
import com.ruleup.ruleup_backend.verification.evaluator.TimeWindows;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/**
 * 오늘 하루 진행률({@link DailyProgress}) 계산 — 홈 진행률 목록과 상세 「오늘 인증」이 <b>같은 함수</b>를 쓴다.
 *
 * <p><b>숫자는 판정 근거(evidence)에서 읽는다.</b> 평가기가 sync 마다 그날 원본 전부로 다시 계산해 남기는
 * 값이라, 화면 숫자와 판정이 같은 기준이 된다. 확정(성공·실패) 뒤에는 sync 가 그 날을 다시 평가하지 않으므로
 * 근거도 판정 당시 값으로 고정된다 — 1만 보를 채운 뒤 더 걸어도 숫자가 오르지 않는다.
 *
 * <p>목표도 근거에 남은 값을 먼저 쓴다. 판정이 실제로 비교한 값이라서다. 아직 근거가 없으면(오늘 신호 없음)
 * 설정값을 쓰고 current 는 0, measuredAt 은 null 이다.
 *
 * <p><b>순수 함수다</b> — 조회는 호출하는 쪽이 한다.
 */
public final class DailyProgressCalculator {

    private DailyProgressCalculator() {}

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 무엇을 세는지 · 단위 · 근거 키 · 근거값을 단위로 바꾸는 배수. */
    private record Spec(String metric, String unit, String goalType,
                        String currentKey, String goalKey, Number configGoal, double scale) {}

    /**
     * @param config        그 방의 인증 설정
     * @param setupStatus   멤버 셋업 상태 — 셋업 전이면 판정을 건너뛰므로 진행률도 없다
     * @param isTarget      오늘이 판정 대상일인가
     * @param dailyStatus   오늘 판정 행의 상태(행이 없으면 null)
     * @param evidence      주 방식의 판정 근거(없으면 null)
     * @param evaluatedAt   근거를 마지막으로 계산한 시각 — 측정 시각이 없는 옛 근거의 대체값
     * @return 하루에 쌓이는 양이 없는 루틴·비대상일·셋업 전이면 null
     */
    public static DailyProgress of(VerificationConfig config, SetupStatus setupStatus, boolean isTarget,
                                   VerificationStatus dailyStatus, Map<String, Object> evidence,
                                   Instant evaluatedAt) {
        if (config == null || setupStatus == SetupStatus.PENDING_SETUP) return null;
        if (dailyStatus == VerificationStatus.NOT_TARGET || dailyStatus == VerificationStatus.NOT_REQUIRED) return null;
        // 이미 난 판정이 대상일 여부보다 앞선다 — 「오늘 인증」 상태와 같은 순서다
        // (방금 채워 그 주 몫이 찬 순간 「오늘은 아님」이 방금의 성공을 덮지 않게).
        boolean terminal = dailyStatus != null && dailyStatus.isTerminal();
        if (!terminal && !isTarget) return null;

        Spec spec = specOf(config);
        if (spec == null) return null;

        Double goal = number(evidence, spec.goalKey());
        if (goal == null && spec.configGoal() != null) goal = spec.configGoal().doubleValue();
        if (goal == null) return null;
        long target = Math.round(goal * spec.scale());
        // 한도 0 인 금지형(밤 11시 이후 폰 끄기)은 쌓이는 양이 아니라 「썼나 안 썼나」다.
        if (target < 1) return null;

        Double measured = number(evidence, spec.currentKey());
        int current = (measured == null) ? 0 : (int) Math.max(Math.floor(measured * spec.scale()), 0);
        String measuredAt = (measured == null) ? null : measuredAt(evidence, evaluatedAt);

        return new DailyProgress(spec.metric(), spec.unit(), spec.goalType(),
                current, (int) Math.min(target, Integer.MAX_VALUE), rate(current, target), measuredAt);
    }

    /** 0~100, 내림, 상한 100 — 내림이라 100 은 실제로 채웠을 때만 나온다. */
    static int rate(long current, long target) {
        if (target <= 0 || current <= 0) return 0;
        if (current >= target) return 100;
        return (int) (current * 100 / target);
    }

    /**
     * 방식별로 무엇을 세는가. 하루에 쌓이는 양이 없는 방식은 null 이다 — 기상·수면은 시각 하나,
     * 직접 체크는 했다/안 했다, 장소 피하기는 들어갔다/안 들어갔다로 갈린다.
     */
    private static Spec specOf(VerificationConfig config) {
        VerificationMethod method = config.primaryMethod();
        if (method == null || config.isManual()) return null;
        return switch (method) {
            case HEALTH -> health(config.health());
            case SCREEN_TIME -> screenTime(config.screenTime());
            case GPS_PRESENCE -> (VerificationPolarity.of(config) == Polarity.CONSTRAINT) ? null : stay(config.gps());
            default -> null;
        };
    }

    private static Spec health(HealthConfig cfg) {
        if (cfg == null) return null;
        HealthMetric metric = (cfg.metric() != null) ? cfg.metric() : HealthMetric.DISTANCE;
        return switch (metric) {
            case STEPS -> new Spec("STEPS", "STEP", "AT_LEAST", "value", "goal", cfg.goal(), 1);
            // 거리 목표·기록은 km 다 — 미터로 내리고 km 표기는 앱이 바꾼다.
            case DISTANCE -> new Spec("DISTANCE", "METER", "AT_LEAST", "value", "goal", cfg.goal(), 1000);
            // 운동 시간은 명세의 metric 4종에 없다 — 화면이 그릴 자리가 정해지기 전까지 내리지 않는다.
            case EXERCISE_DURATION -> null;
        };
    }

    private static Spec screenTime(ScreenTimeConfig cfg) {
        if (cfg == null) return null;
        String goalType = (cfg.mode() == ScreenTimeMode.MAX) ? "AT_MOST" : "AT_LEAST";
        return new Spec("USAGE_TIME", "MINUTE", goalType, "usageMinutes", "goalMinutes", cfg.goalMinutes(), 1);
    }

    private static Spec stay(GpsConfig cfg) {
        if (cfg == null) return null;
        return new Spec("STAY_TIME", "MINUTE", "AT_LEAST", "dwellMinutes", "goalMinutes", cfg.dwellMinutes(), 1);
    }

    /**
     * 근거에 남은 측정 시각. 이 키가 생기기 전에 계산된 근거는 평가 시각으로 대신한다 —
     * 측정분이 있는데 null 을 주면 앱이 「오늘 신호 없음」으로 읽는다.
     */
    private static String measuredAt(Map<String, Object> evidence, Instant evaluatedAt) {
        Object raw = (evidence != null) ? evidence.get(MethodSignalTypes.MEASURED_AT_KEY) : null;
        Instant at = (raw != null) ? TimeWindows.parseInstant(raw.toString()) : null;
        if (at == null) at = evaluatedAt;
        return (at == null) ? null : ZonedDateTime.ofInstant(at, KST).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private static Double number(Map<String, Object> evidence, String key) {
        if (evidence == null || key == null) return null;
        Object v = evidence.get(key);
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) {
            try { return Double.parseDouble(s.trim()); } catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }
}
