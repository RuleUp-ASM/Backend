package com.ruleup.ruleup_backend.notification.reminder;

import com.ruleup.ruleup_backend.challenge.domain.Challenge;
import com.ruleup.ruleup_backend.challenge.domain.ChallengeMember;
import com.ruleup.ruleup_backend.challenge.repository.ChallengeRepository;
import com.ruleup.ruleup_backend.common.verification.VerificationStatus;
import com.ruleup.ruleup_backend.notification.domain.RoutineLabels;
import com.ruleup.ruleup_backend.notification.repository.NotificationMuteRepository;
import com.ruleup.ruleup_backend.verification.domain.VerificationDaily;
import com.ruleup.ruleup_backend.verification.repository.VerificationDailyRepository;
import com.ruleup.ruleup_backend.verification.service.VerificationConfigFactory;
import com.ruleup.ruleup_backend.verification.service.VerificationTargetDays;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 리마인더 대상 판정 — 고정 슬롯({@link RoutineReminderBatch})과 맞춤 tick({@code PersonalRoutineReminderBatch})이
 * <b>같은 근거</b>로 대상을 고르게 한 곳에 둔다. 둘이 따로 구현하면 「한쪽은 보내고 한쪽은 안 보낸다」가 생긴다.
 *
 * <h4>판정 대상일은 하나의 근거만 쓴다</h4>
 * {@link VerificationTargetDays} 를 그대로 부른다. 여기서 요일·빈도 계산을 다시 구현하면
 * 00시 판정 배치와 답이 갈려 「알림은 왔는데 판정 대상이 아니었다」가 생긴다.
 *
 * <h4>음소거는 푸시만 막는다</h4>
 * 음소거한 방의 루틴도 집계에 넣어 알림 센터에는 쌓는다 — 음소거는 어느 알림이든 푸시만 막는다
 * (09-28 결정, QA NOTI-03·04). 푸시 차단은 발송 단계의 음소거 판정({@code DispatchDecision})이
 * 대표 챌린지로 한다. 그래서 대표는 <b>음소거하지 않은 방을 먼저</b> 고른다 — 음소거한 방이 대표가
 * 되면 음소거하지 않은 방의 미인증 루틴 푸시까지 함께 막힌다. 전부 음소거했을 때만 푸시가 빠진다.
 *
 * <h4>남은 루틴을 이름으로 싣는다</h4>
 * 한 건으로 묶는 대신 본문에 남은 루틴(방) 이름을 싣는다 — 「물 마시기, 러닝 외 1개」. 순서는 챌린지 id 라
 * 실행마다 같다. 음소거한 방도 목록에 든다(알림 센터 기록이므로).
 */
@Component
public class ReminderTargetResolver {

    private final ChallengeRepository challengeRepository;
    private final VerificationDailyRepository dailyRepository;
    private final NotificationMuteRepository muteRepository;
    private final VerificationConfigFactory configFactory;

    public ReminderTargetResolver(ChallengeRepository challengeRepository,
                                  VerificationDailyRepository dailyRepository,
                                  NotificationMuteRepository muteRepository,
                                  VerificationConfigFactory configFactory) {
        this.challengeRepository = challengeRepository;
        this.dailyRepository = dailyRepository;
        this.muteRepository = muteRepository;
        this.configFactory = configFactory;
    }

    /** 한 유저의 리마인더 — 딥링크가 가리킬 대표 방과 남은 루틴 이름(챌린지 id 순). */
    public record Pending(UUID representative, List<String> labels) {}

    /**
     * 주어진 멤버십 중 오늘 아직 인증하지 않은 루틴을 가진 유저 → 대표 챌린지·남은 루틴.
     *
     * <p>멤버십의 활성 여부는 호출부가 고른다(고정 슬롯은 활성 조회 결과, 맞춤 tick 은 id 로 다시 읽어 확인).
     * 여기서는 방 삭제·판정 대상일·오늘 결론 여부만 본다.
     *
     * <p>대표는 <b>음소거하지 않은 방 중 가장 작은 챌린지 id</b>다(전부 음소거면 전체 중 가장 작은 id).
     * 오늘 마감은 전부 23:59 KST 로 같아 「가장 급한 방」이라는 기준이 없고, 임의로 고르면 실행마다
     * 딥링크가 바뀌어 재시도 판정이 흔들린다.
     */
    public Map<UUID, Pending> resolve(List<ChallengeMember> members, LocalDate today) {
        if (members.isEmpty()) return Map.of();

        Map<UUID, Challenge> challenges = new HashMap<>();
        challengeRepository.findAllById(members.stream()
                        .map(ChallengeMember::getChallengeId).distinct().toList())
                .forEach(c -> challenges.put(c.getId(), c));

        List<UUID> userIds = members.stream().map(ChallengeMember::getUserId).distinct().toList();
        Map<UUID, Set<UUID>> muted = new HashMap<>();
        muteRepository.findByUserIdIn(userIds).forEach(m -> muted
                .computeIfAbsent(m.getUserId(), k -> new HashSet<>()).add(m.getChallengeId()));

        Set<UUID> settled = settledMemberIds(userIds, today);

        // LinkedHashMap 이라 삽입 순서가 유지된다. 정렬은 아래에서 챌린지 id 로 한 번 더 한다.
        Map<UUID, UUID> byUser = new LinkedHashMap<>();
        Map<UUID, TreeMap<UUID, String>> labels = new HashMap<>();
        for (ChallengeMember member : members) {
            if (settled.contains(member.getId())) continue;   // 이미 인증했거나 대상이 아니다

            Challenge challenge = challenges.get(member.getChallengeId());
            if (challenge == null || challenge.getDeletedAt() != null) continue;

            if (VerificationTargetDays.of(configFactory.build(challenge), challenge, member, today)
                    != VerificationTargetDays.Disposition.EVALUATE) continue;

            Set<UUID> mine = muted.getOrDefault(member.getUserId(), Set.of());
            byUser.merge(member.getUserId(), challenge.getId(),
                    (kept, candidate) -> representative(kept, candidate, mine));
            labels.computeIfAbsent(member.getUserId(), k -> new TreeMap<>())
                    .put(challenge.getId(), RoutineLabels.of(challenge));
        }
        Map<UUID, Pending> pending = new LinkedHashMap<>();
        byUser.forEach((userId, representative) -> pending.put(userId,
                new Pending(representative, List.copyOf(labels.get(userId).values()))));
        return pending;
    }

    /** 음소거하지 않은 방이 먼저, 같으면 작은 id. */
    private static UUID representative(UUID kept, UUID candidate, Set<UUID> muted) {
        boolean keptMuted = muted.contains(kept), candidateMuted = muted.contains(candidate);
        if (keptMuted != candidateMuted) return keptMuted ? candidate : kept;
        return kept.compareTo(candidate) <= 0 ? kept : candidate;
    }

    /**
     * 오늘 이미 결론이 난 멤버십 — 인증했거나 대상이 아닌 건이다. 유저 단위로 <b>한 번에</b> 읽는다.
     * 건당 조회하면 6만 멤버십에서 N+1 이 난다.
     */
    private Set<UUID> settledMemberIds(List<UUID> userIds, LocalDate today) {
        Set<UUID> settled = new HashSet<>();
        for (VerificationDaily daily : dailyRepository.findByUserIdInAndTargetDate(userIds, today)) {
            if (daily.getStatus() != VerificationStatus.PENDING)
                settled.add(daily.getChallengeMemberId());
        }
        return settled;
    }
}
