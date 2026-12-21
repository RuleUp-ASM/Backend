package com.ruleup.ruleup_backend.score.service;

import com.ruleup.ruleup_backend.score.domain.IncidentType;
import com.ruleup.ruleup_backend.score.domain.UserScoreSummary;
import com.ruleup.ruleup_backend.score.repository.UserScoreSummaryRepository;

import com.ruleup.ruleup_backend.score.ScoreInput;

import com.ruleup.ruleup_backend.challenge.lifecycle.*;
import com.ruleup.ruleup_backend.score.domain.*;
import com.ruleup.ruleup_backend.verification.config.VerificationProperties;
import com.ruleup.ruleup_backend.verification.repository.VerificationDailyRepository;
import com.ruleup.ruleup_backend.verification.domain.VerifiedVia;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

/** Adapts confirmed source records to complete, replayable scoring requests. */
@Service @RequiredArgsConstructor
public class ScoreService {
    private final ScoreProcessor processor;
    private final ChallengeScoreInputs cycleInputs;
    private final ChallengeScoreSource challengeSource;
    private final VerificationDailyRepository daily;
    private final UserScoreSummaryRepository summaries;
    private final EntityManager em;
    private final VerificationProperties verificationProperties;
    private static final ZoneId KST=ZoneId.of("Asia/Seoul");
    public UserScoreSummary initialize(UUID user) {
        em.flush();processor.process(user,"signup",processor.inputHash(List.of()),List.of(),false);
        return summaries.findById(user).orElseThrow();
    }
    public void reconcileCycle(UUID user,UUID challenge,int no) { reconcile(user,challenge,no,false,null); }
    public void recompute(UUID user,UUID challenge,int no,UUID original) { reconcile(user,challenge,no,true,original); }
    /** The cycle as scored: the stored snapshot once any input used it, otherwise built from the current source. */
    public Optional<ScoreInput.CycleSpec> cycleSpec(UUID user,UUID challenge,int no) {
        return processor.cycleSnapshot(user,challenge,no).or(()->cycleInputs.cycle(user,challenge,no));
    }
    private void reconcile(UUID user,UUID challenge,int no,boolean correction,UUID original) {
        var spec=cycleSpec(user,challenge,no);
        if(spec.isEmpty())return;
        List<ScoreInput> inputs=dailyInputs(user,challenge,spec.get());
        if(inputs.isEmpty())return;
        String hash=processor.inputHash(inputs);
        processor.process(user,(correction?"correction:"+original+":":"daily:")+hash,hash,inputs,correction);
    }
    private List<ScoreInput> dailyInputs(UUID user,UUID challenge,ScoreInput.CycleSpec spec) {
        List<ScoreInput> inputs=new ArrayList<>();
        for(var d:daily.findByUserIdAndChallengeIdAndTargetDateBetween(user,challenge,spec.startOn(),spec.endOn())) {
            if(d.isPending() || d.hasInvalidFailure() || !spec.eligibleDates().contains(d.getTargetDate()) || d.getVerifiedVia()==VerifiedVia.MANUAL)continue;
            String result=d.getStatus().name();
            if(!Set.of("SUCCESS","FAILED").contains(result))result="INVALID";
            var old=processor.original(user,ScoreInput.Kind.DAILY,d.getId().toString());
            var input=new ScoreInput(ScoreInput.Kind.DAILY,d.getId().toString(),Math.toIntExact(d.getScoreVersion()),
                    old.map(ScoreInput::effectiveAt).orElse(d.getTargetDate().atStartOfDay(KST).toInstant()),"AUTO",spec,d.getTargetDate(),result,null,challenge,0,0,false);
            inputs.add(input);
        }
        return inputs;
    }
    public void closeCycle(UUID user,UUID challenge,int no) {
        var spec=cycleSpec(user,challenge,no);
        if(spec.isEmpty())return;
        var c=spec.get();List<ScoreInput> inputs=dailyInputs(user,challenge,c);
        inputs.addAll(absentDates(user,challenge,c));
        if(inputs.size()!=c.eligibleDates().size())throw new IllegalStateException("SCORE_DATES_NOT_FINAL");
        inputs.add(new ScoreInput(ScoreInput.Kind.CLOSE,c.cycleId().toString(),1,c.closesAt(),"AUTO",c,null,null,null,challenge,0,0,false));
        // The close source is stable; the complete input hash includes every finalized date.
        String hash=processor.inputHash(inputs);processor.process(user,"close:"+hash,hash,inputs,false);
    }
    /**
     * Eligible dates that will never get a verification row, as INVALID (QA TIER-15 B3).
     *
     * <p>Rows are opened by sync or by the no-signal materializer, which only covers READY members and looks back a
     * bounded number of days. A day outside that (setup never finished, left and rejoined mid-cycle) has no row,
     * and closing used to wait for it forever — the cycle never closed and every later cycle failed with
     * SCORE_PREVIOUS_CYCLE_OPEN. Once the materializer can no longer reach a date, it is final as "not judged",
     * the same judgement NOT_TARGET days get. Dates with any row (even PENDING) are left to the verification flow.
     */
    private List<ScoreInput> absentDates(UUID user,UUID challenge,ScoreInput.CycleSpec spec) {
        Set<LocalDate> judged=new HashSet<>();
        for(var d:daily.findByUserIdAndChallengeIdAndTargetDateBetween(user,challenge,spec.startOn(),spec.endOn()))judged.add(d.getTargetDate());
        // The materializer fills D-2 back through catch-up days; anything older is out of its reach.
        LocalDate reachable=LocalDate.now(KST).minusDays(1L+verificationProperties.materializeCatchupDays());
        List<ScoreInput> out=new ArrayList<>();
        for(LocalDate date:spec.eligibleDates()) {
            if(judged.contains(date) || !date.isBefore(reachable))continue;
            out.add(new ScoreInput(ScoreInput.Kind.DAILY,"absent:"+challenge+":"+user+":"+date,1,date.atStartOfDay(KST).toInstant(),
                    "AUTO",spec,date,"INVALID",null,challenge,0,0,false));
        }
        return out;
    }
    public void applyIncident(UUID user,UUID challenge,IncidentType type,String source,int weeks) {
        var old=processor.original(user,ScoreInput.Kind.INCIDENT,type+":"+source);
        ScoreInput i=old.orElseGet(()->new ScoreInput(ScoreInput.Kind.INCIDENT,type+":"+source,1,Instant.now(),
                challengeSource.findById(challenge).map(c->c.automatic()?"AUTO":"MANUAL").orElseThrow(()->new IllegalStateException("SCORE_INCIDENT_SOURCE_MISSING")),
                null,null,null,type,challenge,type.deduction(weeks),weeks,type.deduction(weeks)==0));
        submitIncident(user,i);
    }
    public void submitIncident(UUID user,ScoreInput input) {
        String hash=processor.inputHash(List.of(input));processor.process(user,"incident:"+input.sourceId()+":"+input.sourceVersion(),hash,List.of(input),false);
    }
}
