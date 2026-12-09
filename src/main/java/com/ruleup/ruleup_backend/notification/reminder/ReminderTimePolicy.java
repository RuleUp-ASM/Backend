package com.ruleup.ruleup_backend.notification.reminder;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * 맞춤 리마인더 시각 판정 — 노션 「알림 개인화 추가」 테크 스펙 백엔드 4절. 순수 함수다.
 *
 * <h4>표본</h4>
 * 최근 28일 수동 체크 성공의 {@code verifiedAt}(체크한 순간) 을 KST 분으로 본다. 단 <b>리마인더를 받고
 * 20분 안에 한 체크는 뺀다</b> — 그대로 쓰면 고정 리마인더를 보고 바로 체크한 기록이 표본을 채워 결과가
 * 08·12·19시로 되돌아간다(오픈 이슈 #6).
 *
 * <h4>판정</h4>
 * 유효 표본 6회 이상 → IQR 120분 이하 → 평소 시각 30분 전을 10분 단위로 내려 08:00~20:50 에 맞춘 뒤
 * 남는 리드가 10~90분. 하나라도 어긋나면 맞춤을 주지 않는다(행 삭제 = 고정 슬롯).
 *
 * <h4>히스테리시스</h4>
 * 새 중앙값이 기존 평소 시각과 30분 미만 차이면 기존 값을 유지한다 — 없으면 중앙값이 매일 몇 분씩
 * 흔들려 리마인더 시각이 고정되지 않는다.
 *
 * <h4>홀드아웃</h4>
 * 유저 id 로 결정적이다. 재계산해도 그룹이 바뀌지 않고, 한 유저의 루틴이 두 그룹에 나뉘지 않는다.
 */
public final class ReminderTimePolicy {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 표본 기간 — 요일 패턴 4회분. */
    public static final int WINDOW_DAYS = 28;
    /** 최소 유효 표본. */
    public static final int MIN_SAMPLES = 6;
    /** IQR 상한(분). */
    public static final int MAX_SPREAD_MIN = 120;
    /** 평소 시각보다 앞당기는 분. */
    public static final int LEAD_MIN = 30;
    /** 클램프 후 허용 리드(분, 양끝 포함). */
    public static final int MIN_LEAD = 10;
    public static final int MAX_LEAD = 90;
    /** 발송 가능 범위 — 08:00 ~ 20:50 KST. 21:00 부터는 야간이다. */
    public static final int SEND_FROM = 8 * 60;
    public static final int SEND_TO = 20 * 60 + 50;
    /** 새 중앙값과 기존 값 차이가 이 미만이면 기존 값을 유지한다. */
    public static final int HYSTERESIS_MIN = 30;
    /** 리마인더 적재 후 이 시간 안의 체크는 표본에서 뺀다. */
    public static final Duration REMINDER_SHADOW = Duration.ofMinutes(20);
    /** 대조군 유저 비율(%). */
    public static final int HOLDOUT_PERCENT = 20;

    private ReminderTimePolicy() {}

    /** 판정 결과 — 맞춤을 주거나({@link Eligible}) 이유와 함께 주지 않는다({@link Skipped}). */
    public sealed interface Result permits Eligible, Skipped {}

    public record Eligible(int usualMinute, int remindMinute, int sampleCount, int spreadMinutes)
            implements Result {}

    public record Skipped(SkipReason reason) implements Result {}

    public enum SkipReason { SAMPLES, SPREAD, LEAD }

    /**
     * @param checks 체크 시각(28일 창 안, 수동 체크 성공)
     * @param reminders 같은 유저가 받은 리마인더 적재 시각
     * @param previousUsual 기존 행의 평소 시각, 없으면 null
     */
    public static Result decide(Collection<Instant> checks, Collection<Instant> reminders, Integer previousUsual) {
        List<Integer> minutes = new ArrayList<>(checks.size());
        for (Instant check : checks) {
            if (shadowed(check, reminders)) continue;
            minutes.add(minuteOfDay(check));
        }
        if (minutes.size() < MIN_SAMPLES) return new Skipped(SkipReason.SAMPLES);

        minutes.sort(null);
        int q1 = nearestRank(minutes, 25), median = nearestRank(minutes, 50), q3 = nearestRank(minutes, 75);
        int spread = q3 - q1;
        if (spread > MAX_SPREAD_MIN) return new Skipped(SkipReason.SPREAD);

        int usual = (previousUsual != null && Math.abs(median - previousUsual) < HYSTERESIS_MIN)
                ? previousUsual : median;
        int remind = remindMinute(usual);
        int lead = usual - remind;
        if (lead < MIN_LEAD || lead > MAX_LEAD) return new Skipped(SkipReason.LEAD);

        return new Eligible(usual, remind, minutes.size(), spread);
    }

    /** 평소 시각 30분 전을 10분 단위로 내리고 08:00~20:50 에 맞춘다. */
    public static int remindMinute(int usualMinute) {
        int raw = Math.floorDiv(usualMinute - LEAD_MIN, 10) * 10;
        return Math.clamp(raw, SEND_FROM, SEND_TO);
    }

    /** 대조군인가 — 유저 id 로만 정해진다. */
    public static boolean holdout(UUID userId) {
        return Math.floorMod(userId.hashCode(), 100) < HOLDOUT_PERCENT;
    }

    /** KST 자정 기준 분. */
    public static int minuteOfDay(Instant at) {
        ZonedDateTime kst = at.atZone(KST);
        return kst.getHour() * 60 + kst.getMinute();
    }

    /** nearest-rank 백분위 — 정렬된 목록의 ceil(p/100 · n) 번째 값. */
    static int nearestRank(List<Integer> sorted, int percent) {
        int rank = (int) Math.ceil(percent / 100.0 * sorted.size());
        return sorted.get(Math.max(rank, 1) - 1);
    }

    /** 리마인더 적재 시각 r 에 대해 r ≤ check < r + 20분 이면 그 리마인더가 유도한 체크로 본다. */
    private static boolean shadowed(Instant check, Collection<Instant> reminders) {
        for (Instant r : reminders) {
            if (!check.isBefore(r) && check.isBefore(r.plus(REMINDER_SHADOW))) return true;
        }
        return false;
    }
}
