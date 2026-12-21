package com.ruleup.ruleup_backend.challenge.lifecycle;

import com.ruleup.ruleup_backend.score.service.ScoreService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static com.ruleup.ruleup_backend.score.ScoreKeys.bytes;
import static com.ruleup.ruleup_backend.score.ScoreKeys.uuid;

/** Challenge-owned close confirmation. ScoreService also requires every eligible date to be final. */
@Component @RequiredArgsConstructor @Slf4j
public class ChallengeScoreClosure {
    private final JdbcTemplate jdbc;
    private final ChallengeScoreSource sources;
    private final ScoreService scores;

    /**
     * Reasons that only mean "not yet". A date with no row closes as INVALID once the materializer can no longer
     * reach it ({@code materializeCatchupDays}, 7 days), so these settle by themselves. They used to be logged
     * with a stack trace on every 1-minute pass — 2026-12 prod: ~13,000 WARN a day for 9 memberships, most of
     * the service's log volume.
     */
    private static final Set<String> WAITING = Set.of("SCORE_DATES_NOT_FINAL", "SCORE_PREVIOUS_CYCLE_OPEN");
    /** A deferral still open after this long is repeated at WARN so it is not lost after the first line. */
    private static final Duration REMIND_EVERY = Duration.ofHours(24);

    private record Deferral(Instant since, Instant warnedAt) {}
    private final Map<String, Deferral> deferred = new ConcurrentHashMap<>();

    @SchedulerLock(name = "ChallengeScoreClosure.closeFinishedCycles", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
    @Scheduled(fixedDelay=60000,initialDelay=60000)
    public void closeFinishedCycles() {
        var rows=jdbc.queryForList("SELECT user_id,challenge_id,cycle_start_on FROM cycle_score_states WHERE closed_at IS NULL AND cycle_end_on<? ORDER BY cycle_start_on",LocalDate.now(ZoneId.of("Asia/Seoul")).minusDays(1));
        Set<String> open=new HashSet<>();
        for(var row:rows) {
            UUID user=uuid((byte[])row.get("user_id")),challenge=uuid((byte[])row.get("challenge_id"));
            var source=sources.findById(challenge);
            if(source.isEmpty())continue;
            LocalDate start=source.get().getStartDate();
            int no=(int)(ChronoUnit.DAYS.between(start,((java.sql.Date)row.get("cycle_start_on")).toLocalDate())/7)+1;
            String key=user+":"+challenge+":"+no;
            try {
                closeSkippedEarlierCycles(user,challenge,start,no);
                scores.closeCycle(user,challenge,no);
                Deferral was=deferred.remove(key);
                if(was!=null)log.info("score close done after deferral userId={} challengeId={} cycle={} deferredFor={}",user,challenge,no,Duration.between(was.since(),Instant.now()));
            }
            catch(RuntimeException e) { open.add(key);defer(key,user,challenge,no,e); }
        }
        deferred.keySet().retainAll(open);
    }

    /**
     * Earlier cycles of the same membership that never got a score state are closed first.
     *
     * <p>A state row is created only when a daily input is scored. A cycle in which the member had no scoreable
     * day (setup not finished, app never opened) therefore has no row, so this job — which walks the rows —
     * never visits it, and the next cycle's close fails with SCORE_PREVIOUS_CYCLE_MISSING forever (2026-12 prod:
     * one membership stuck for 2+ weeks). Closing it scores its absent dates as INVALID, the same as any other
     * date the materializer can no longer reach; an INVALID cycle moves no score and no streak.
     */
    private void closeSkippedEarlierCycles(UUID user,UUID challenge,LocalDate start,int no) {
        if(no<=1)return;
        var spec=scores.cycleSpec(user,challenge,no);
        if(spec.isEmpty())return;
        int first=Math.max(1,(int)(ChronoUnit.DAYS.between(start,spec.get().firstScorableOn())/7)+1);
        for(int k=first;k<no;k++) {
            Integer states=jdbc.queryForObject("SELECT COUNT(*) FROM cycle_score_states WHERE user_id=? AND challenge_id=? AND cycle_start_on=?",
                    Integer.class,bytes(user),bytes(challenge),start.plusDays(7L*(k-1)));
            // A cycle with a state has its own row in this pass (rows are ordered by cycle start).
            if(states!=null && states>0)continue;
            scores.closeCycle(user,challenge,k);
            log.info("score close filled skipped cycle userId={} challengeId={} cycle={} before={}",user,challenge,k,no);
        }
    }

    private void defer(String key,UUID user,UUID challenge,int no,RuntimeException e) {
        Instant now=Instant.now();
        Deferral was=deferred.get(key);
        boolean waiting=WAITING.contains(e.getMessage());
        if(was!=null && now.isBefore(was.warnedAt().plus(REMIND_EVERY))) {
            log.debug("score close deferred userId={} challengeId={} cycle={} reason={}",user,challenge,no,e.getMessage());
            return;
        }
        Instant since=was==null?now:was.since();
        deferred.put(key,new Deferral(since,now));
        Duration age=Duration.between(since,now);
        if(waiting) log.info("score close deferred userId={} challengeId={} cycle={} reason={} deferredFor={}",user,challenge,no,e.getMessage(),age);
        else log.warn("score close deferred userId={} challengeId={} cycle={} reason={} deferredFor={}",user,challenge,no,e.getMessage(),age,e);
    }
}
