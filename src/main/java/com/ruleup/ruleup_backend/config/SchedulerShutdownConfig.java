package com.ruleup.ruleup_backend.config;

import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 종료가 시작되면 예약 작업을 <b>가장 먼저</b> 멈춘다 (#345).
 *
 * <p>예전에는 {@code spring.task.scheduling.shutdown.await-termination=true} 였다. 그 값은 스프링의
 * 「조기 종료」(컨텍스트가 닫히기 시작하면 새 작업을 띄우지 않는다)를 끄고, 스케줄러를 빈 파기 단계에서야
 * 멈추게 한다. 그 사이 Redis(Lettuce, phase 0)·JPA 가 먼저 닫히는데 스케줄러는 cron 시각마다 작업을 계속
 * 띄웠다 — 배포 때마다 종료 중인 옛 컨테이너에서 {@code LettuceConnectionFactory has been STOPPED} 가
 * 났다(prod 10/23 19:40, 12/09 15:55). 하루 한 번 도는 배치와 겹치면 ShedLock 이 잡힌 채 실패해 그날
 * 회차를 건너뛸 수 있다.
 *
 * <p>이제는 조기 종료를 쓴다(yaml 의 {@code await-termination=false}). 컨텍스트가 닫히기 시작하는 순간
 * 실행기를 {@code shutdown()} 하고, 스케줄러의 수명 주기 정지(phase {@code Integer.MAX_VALUE/2})가
 * 이미 돌고 있는 작업이 끝나기를 기다린 뒤에야 Redis(phase 0)가 닫힌다.
 *
 * <p>남는 구멍이 하나 있다. {@code @Scheduled(cron)} 은 다음 실행을 <b>지연 작업</b> 한 건으로 예약해
 * 두는데, {@code ScheduledThreadPoolExecutor} 는 기본값으로 shutdown 뒤에도 그 지연 작업을 시각이 되면
 * 실행한다. 그러면 종료 중에 cron 이 또 뜬다. 그래서 그 정책을 끈다 — shutdown 하는 순간 대기 중인
 * 예약은 버리고, 새 컨테이너가 다음 회차를 맡는다.
 */
@Configuration
public class SchedulerShutdownConfig {

    @Bean
    ThreadPoolTaskSchedulerCustomizer dropPendingScheduledRunsOnShutdown() {
        return scheduler -> {
            scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            scheduler.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        };
    }
}
