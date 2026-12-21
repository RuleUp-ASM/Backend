package com.ruleup.ruleup_backend.config;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 종료가 시작된 뒤에는 이미 예약돼 있던 다음 회차(cron 의 지연 작업)가 뜨지 않는다 (#345). */
class SchedulerShutdownConfigTest {

    @Test
    void pendingRunIsDroppedOnceShutdownBegins() throws Exception {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        new SchedulerShutdownConfig().dropPendingScheduledRunsOnShutdown().customize(scheduler);
        scheduler.initialize();
        CountDownLatch ran = new CountDownLatch(1);
        scheduler.schedule(ran::countDown, Instant.now().plusMillis(300));

        scheduler.initiateShutdown();   // 컨텍스트가 닫히기 시작할 때 스프링이 부르는 조기 종료

        assertThat(ran.await(800, TimeUnit.MILLISECONDS)).isFalse();
        assertThat(scheduler.getScheduledExecutor().isTerminated()).isTrue();
    }

    @Test
    void withoutThePolicyThePendingRunStillFires() throws Exception {
        // 대조군 — 기본 정책이면 shutdown 뒤에도 예약된 회차가 실행된다(옛 동작).
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.initialize();
        CountDownLatch ran = new CountDownLatch(1);
        scheduler.schedule(ran::countDown, Instant.now().plusMillis(300));

        scheduler.initiateShutdown();

        assertThat(ran.await(2, TimeUnit.SECONDS)).isTrue();
    }
}
