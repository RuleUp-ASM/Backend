package com.ruleup.ruleup_backend.verification.service;

import com.ruleup.ruleup_backend.verification.domain.VerificationMethod;
import com.ruleup.ruleup_backend.verification.evaluator.TimeWindows;
import com.ruleup.ruleup_backend.verification.signal.SyncSignal;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import java.util.List;
import java.util.Set;

/**
 * 판정 방식 → 그 판정이 읽는 신호 타입.
 *
 * <p>두 곳이 같은 답을 내야 한다. 권한 공백(gap)을 방식에 맞춰 해석할 때와, 확정 시점에
 * <b>「신호가 아예 없었다」와 「신호는 있었는데 모자랐다」를 가를 때</b>다. 두 곳이 어긋나면
 * 걸음 신호만 올린 사용자의 장소 인증이 「목표 미달」로 확정된다 — 실제로는 위치 신호를
 * 한 번도 못 받은 것이라 사유가 다르고, 유저에게 보여 줄 안내도 다르다.
 */
public final class MethodSignalTypes {

    private MethodSignalTypes() {}

    /** 그 방식이 입력으로 쓰는 신호 타입(대문자). 와이어 별칭도 함께 담는다. */
    public static Set<String> of(VerificationMethod method) {
        if (method == null) return Set.of();
        return switch (method) {
            case GPS_PRESENCE, GPS_DISTANCE ->
                    Set.of("GEOFENCE", "GEOFENCE_TRANSITION", "LOCATION", "RUNNING_SESSION");
            case HEALTH -> Set.of("HEALTH");
            case SCREEN_TIME -> Set.of("SCREEN_TIME", "USAGE", "APP_USAGE");
            case WAKE -> Set.of("HEALTH");   // 기상은 일어나 걸은 걸음으로 본다(2026-10-15)
            case SLEEP -> Set.of("SLEEP");
            default -> Set.of();
        };
    }

    /** 그 방식이 읽을 신호가 하나라도 있는지. 없으면 판정 근거가 아니라 <b>무신호</b>다. */
    public static boolean anyFor(VerificationMethod method, List<SyncSignal> signals) {
        if (signals == null || signals.isEmpty()) return false;
        Set<String> types = of(method);
        if (types.isEmpty()) return false;
        for (SyncSignal s : signals) {
            if (s != null && s.type() != null && types.contains(s.type().toUpperCase())) return true;
        }
        return false;
    }

    /** 판정 근거(evidence)에 남기는 측정 시각 키 — 하루 진행률의 {@code measuredAt} 이 읽는다. */
    public static final String MEASURED_AT_KEY = "measuredAt";

    /**
     * 그 방식이 읽는 신호 중 <b>가장 늦은 측정 시각</b>. 없으면 null.
     *
     * <p>측정 시각은 신호의 observedAt(ISO·epoch millis 모두) → 없으면 서버 수신 시각 → 그것도 없으면
     * 지금이다. 지금보다 뒤인 시각(기기 시계가 앞선 경우)은 측정으로 치지 않는다.
     */
    public static Instant latestMeasuredAt(VerificationMethod method, List<SyncSignal> signals, Instant now) {
        if (signals == null || signals.isEmpty()) return null;
        Set<String> types = of(method);
        Instant latest = null;
        for (SyncSignal s : signals) {
            if (s == null || s.type() == null || !types.contains(s.type().toUpperCase())) continue;
            Instant at = measuredAt(s, now);
            if (at.isAfter(now)) continue;
            if (latest == null || at.isAfter(latest)) latest = at;
        }
        return latest;
    }

    /**
     * 판정 근거에 측정 시각을 덧붙인 사본. 시각이 없으면 원래 값을 그대로 돌려준다.
     *
     * <p>근거가 한 번 확정되면 다시 쓰이지 않으므로, 이 값도 판정 당시의 것으로 남는다.
     */
    public static Map<String, Object> withMeasuredAt(Map<String, Object> evidence, Instant measuredAt) {
        if (measuredAt == null || evidence == null) return evidence;
        Map<String, Object> out = new HashMap<>(evidence);
        out.put(MEASURED_AT_KEY, measuredAt.toString());
        return out;
    }

    private static Instant measuredAt(SyncSignal signal, Instant now) {
        Instant observed = TimeWindows.parseInstant(signal.observedAt());
        if (observed != null) return observed;
        // 수신 시각은 저장 때 찍혀 이 요청의 now 보다 몇 ms 늦을 수 있다 — 둘 중 이른 값(SyncSignal#receivedAt).
        Instant received = signal.receivedAt();
        return (received == null || received.isAfter(now)) ? now : received;
    }
}
