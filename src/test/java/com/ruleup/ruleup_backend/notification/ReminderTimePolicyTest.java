package com.ruleup.ruleup_backend.notification;

import com.ruleup.ruleup_backend.notification.reminder.ReminderTimePolicy;
import com.ruleup.ruleup_backend.notification.reminder.ReminderTimePolicy.Eligible;
import com.ruleup.ruleup_backend.notification.reminder.ReminderTimePolicy.SkipReason;
import com.ruleup.ruleup_backend.notification.reminder.ReminderTimePolicy.Skipped;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 맞춤 리마인더 시각 판정 — 노션 「알림 개인화 추가」 백엔드 4절·11절 경계값.
 * 스프링을 띄우지 않는다. 판정은 순수 함수다.
 */
class ReminderTimePolicyTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate BASE = LocalDate.of(2026, 11, 2);

    /** BASE + day 일의 KST minute 분. */
    private static Instant at(int day, int minute) {
        return BASE.plusDays(day).atStartOfDay(KST).plusMinutes(minute).toInstant();
    }

    /** 서로 다른 날짜에 같은 분으로 n번 체크. */
    private static List<Instant> daily(int n, int minute) {
        return IntStream.range(0, n).mapToObj(d -> at(d, minute)).toList();
    }

    private static List<Instant> minutes(int... values) {
        List<Instant> out = new ArrayList<>();
        for (int i = 0; i < values.length; i++) out.add(at(i, values[i]));
        return out;
    }

    @Test
    @DisplayName("유효 표본 5회는 맞춤을 주지 않고 6회부터 준다")
    void minSamples() {
        assertThat(ReminderTimePolicy.decide(daily(5, 720), List.of(), null))
                .isEqualTo(new Skipped(SkipReason.SAMPLES));
        assertThat(ReminderTimePolicy.decide(daily(6, 720), List.of(), null))
                .isEqualTo(new Eligible(720, 690, 6, 0));
    }

    @Test
    @DisplayName("IQR 120분까지 허용하고 121분이면 뺀다 — nearest-rank 사분위")
    void spreadBoundary() {
        // n=8 → q1 = 2번째, 중앙값 = 4번째, q3 = 6번째
        assertThat(ReminderTimePolicy.decide(minutes(600, 600, 600, 700, 700, 720, 720, 720), List.of(), null))
                .isEqualTo(new Eligible(700, 670, 8, 120));
        assertThat(ReminderTimePolicy.decide(minutes(600, 600, 600, 700, 700, 721, 721, 721), List.of(), null))
                .isEqualTo(new Skipped(SkipReason.SPREAD));
    }

    @Test
    @DisplayName("리마인더 적재 후 20분 안의 체크는 표본에서 빠진다 — 정확히 20분 뒤는 표본이다")
    void reminderShadowBoundary() {
        List<Instant> fiveOthers = new ArrayList<>(daily(5, 720));
        Instant reminder = at(10, 720);

        List<Instant> within = new ArrayList<>(fiveOthers);
        within.add(at(10, 739));   // 19분 뒤
        assertThat(ReminderTimePolicy.decide(within, List.of(reminder), null))
                .isEqualTo(new Skipped(SkipReason.SAMPLES));

        List<Instant> edge = new ArrayList<>(fiveOthers);
        edge.add(at(10, 740));     // 20분 뒤
        assertThat(ReminderTimePolicy.decide(edge, List.of(reminder), null))
                .isInstanceOf(Eligible.class)
                .extracting(r -> ((Eligible) r).sampleCount()).isEqualTo(6);

        List<Instant> before = new ArrayList<>(fiveOthers);
        before.add(at(10, 719));   // 리마인더 전 체크는 그대로 표본
        assertThat(ReminderTimePolicy.decide(before, List.of(reminder), null)).isInstanceOf(Eligible.class);
    }

    @Test
    @DisplayName("히스테리시스 — 기존 값과 29분 차이면 기존 값을 지키고 30분이면 새 중앙값으로 옮긴다")
    void hysteresis() {
        assertThat(ReminderTimePolicy.decide(daily(6, 729), List.of(), 700))
                .isEqualTo(new Eligible(700, 670, 6, 0));
        assertThat(ReminderTimePolicy.decide(daily(6, 730), List.of(), 700))
                .isEqualTo(new Eligible(730, 700, 6, 0));
        assertThat(ReminderTimePolicy.decide(daily(6, 671), List.of(), 700))
                .isEqualTo(new Eligible(700, 670, 6, 0));
    }

    @Test
    @DisplayName("야간 경계 — 평소 08:09 는 리드 9분이라 빠지고 08:10 은 리드 10분, 22:20 은 리드 90분, 22:21 은 91분이라 빠진다")
    void nightBoundaries() {
        assertThat(ReminderTimePolicy.decide(daily(6, 8 * 60 + 9), List.of(), null))
                .isEqualTo(new Skipped(SkipReason.LEAD));
        assertThat(ReminderTimePolicy.decide(daily(6, 8 * 60 + 10), List.of(), null))
                .isEqualTo(new Eligible(490, 480, 6, 0));
        assertThat(ReminderTimePolicy.decide(daily(6, 22 * 60 + 20), List.of(), null))
                .isEqualTo(new Eligible(1340, 1250, 6, 0));
        assertThat(ReminderTimePolicy.decide(daily(6, 22 * 60 + 21), List.of(), null))
                .isEqualTo(new Skipped(SkipReason.LEAD));
    }

    @Test
    @DisplayName("발송 시각은 평소 30분 전을 10분 단위로 내린다 — 12:47 → 12:10")
    void remindRoundsDown() {
        assertThat(ReminderTimePolicy.remindMinute(12 * 60 + 47)).isEqualTo(12 * 60 + 10);
        assertThat(ReminderTimePolicy.remindMinute(12 * 60 + 40)).isEqualTo(12 * 60 + 10);
        assertThat(ReminderTimePolicy.remindMinute(15)).isEqualTo(480);
    }

    @Test
    @DisplayName("홀드아웃은 유저 id 로만 정해진다 — 다시 계산해도 같고, 대략 20% 다")
    void holdoutIsDeterministic() {
        UUID user = UUID.fromString("0192f6a0-0000-7000-8000-000000000001");
        assertThat(ReminderTimePolicy.holdout(user)).isEqualTo(ReminderTimePolicy.holdout(
                UUID.fromString(user.toString())));

        long held = IntStream.range(0, 10_000)
                .filter(i -> ReminderTimePolicy.holdout(UUID.randomUUID())).count();
        assertThat(held).isBetween(1_700L, 2_300L);
    }
}
