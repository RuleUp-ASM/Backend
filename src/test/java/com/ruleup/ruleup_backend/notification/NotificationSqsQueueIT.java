package com.ruleup.ruleup_backend.notification;

import com.ruleup.ruleup_backend.notification.service.NotificationPublisher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ruleup.ruleup_backend.TestcontainersConfiguration;
import com.ruleup.ruleup_backend.notification.domain.NotificationParams;
import com.ruleup.ruleup_backend.notification.domain.NotificationType;
import com.ruleup.ruleup_backend.notification.queue.NotificationMessage;
import com.ruleup.ruleup_backend.notification.queue.NotificationQueue;
import com.ruleup.ruleup_backend.user.UserRepository;
import com.ruleup.ruleup_backend.user.domain.OAuthProvider;
import com.ruleup.ruleup_backend.user.domain.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.CreateQueueRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.PurgeQueueRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SQS 프로듀서 — <b>실제 SQS API(LocalStack)</b>로 끝까지 검증한다.
 *
 * <p>목으로는 알 수 없는 것을 잡는다. 묶음이 실제로 <b>메시지 하나</b>로 들어가는지,
 * 본문에 렌더링 결과가 다 실려 컨슈머가 {@code notifications} 를 다시 읽지 않아도 되는지,
 * 256KB 한도를 넘지 않는지는 진짜 큐를 상대해야 확인된다.
 *
 * <p>묶음은 처리량의 전제다 — <b>SQS 수신은 호출당 최대 10건</b>이라, 08:00 의 8만 건을 낱개로
 * 보내면 8,000회 수신이 필요하다.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class NotificationSqsQueueIT {

    private static final AtomicInteger SEQ = new AtomicInteger();

    static final LocalStackContainer LOCALSTACK = new LocalStackContainer(
            DockerImageName.parse("localstack/localstack:3.8"))
            .withServices(LocalStackContainer.Service.SQS);

    static String queueUrl;

    static {
        LOCALSTACK.start();
        try (SqsClient bootstrap = SqsClient.builder()
                .region(software.amazon.awssdk.regions.Region.of(LOCALSTACK.getRegion()))
                .endpointOverride(LOCALSTACK.getEndpointOverride(LocalStackContainer.Service.SQS))
                .credentialsProvider(software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
                        .create(software.amazon.awssdk.auth.credentials.AwsBasicCredentials
                                .create(LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .build()) {
            queueUrl = bootstrap.createQueue(CreateQueueRequest.builder()
                    .queueName("ruleup-notifications-test").build()).queueUrl();
        }
    }

    @DynamicPropertySource
    static void sqsProperties(DynamicPropertyRegistry registry) {
        registry.add("app.notification.queue.url", () -> queueUrl);
        registry.add("app.notification.queue.region", LOCALSTACK::getRegion);
        registry.add("app.notification.queue.endpoint",
                () -> LOCALSTACK.getEndpointOverride(LocalStackContainer.Service.SQS).toString());
        registry.add("app.notification.queue.access-key", LOCALSTACK::getAccessKey);
        registry.add("app.notification.queue.secret-key", LOCALSTACK::getSecretKey);
        // 컨슈머를 켜지 않는다. 이 스위트는 **무엇이 큐에 들어갔는가**만 보는데, 컨슈머가 돌면
        // 검증하기 전에 메시지를 집어 삼킨다. 수신 쪽은 NotificationConsumerIT 가 맡는다.
        registry.add("app.notification.queue.consumer-enabled", () -> "false");
    }

    @Autowired NotificationPublisher publisher;
    @Autowired NotificationQueue queue;
    @Autowired UserRepository userRepository;
    @Autowired TransactionTemplate txTemplate;
    @Autowired SqsClient sqsClient;

    private final ObjectMapper om = new ObjectMapper();

    @BeforeEach
    void drain() {
        sqsClient.purgeQueue(PurgeQueueRequest.builder().queueUrl(queueUrl).build());
    }

    private UUID newUser() {
        String tag = "sqs" + System.nanoTime() + SEQ.incrementAndGet();
        return userRepository.save(User.create(OAuthProvider.KAKAO, "sub-" + tag,
                tag + "@example.com", "닉" + SEQ.get(), null, List.of())).getId();
    }

    private List<Message> receiveAll() {
        List<Message> all = new ArrayList<>();
        for (int attempt = 0; attempt < 5; attempt++) {
            List<Message> batch = sqsClient.receiveMessage(ReceiveMessageRequest.builder()
                    .queueUrl(queueUrl).maxNumberOfMessages(10).waitTimeSeconds(1).build())
                    .messages();
            if (batch.isEmpty() && !all.isEmpty()) break;
            all.addAll(batch);
        }
        return all;
    }

    @Test
    @DisplayName("SQS 구현이 기본 큐로 주입된다 — 설정이 있으면 로그 폴백으로 떨어지지 않는다")
    void sqsImplementationIsWired() {
        assertThat(queue.getClass().getSimpleName()).isEqualTo("SqsNotificationQueue");
    }

    @Test
    @DisplayName("적재 커밋 후 메시지가 큐에 들어가고 본문에 렌더링 결과가 다 실린다")
    void messageCarriesRenderedPayload() throws Exception {
        UUID userId = newUser();
        txTemplate.executeWithoutResult(t -> publisher.publish(NotificationEvent.of(
                userId, NotificationType.APPEAL_RESULT,
                Map.of(NotificationParams.APPEAL_ID, "ap-" + SEQ.incrementAndGet()))));

        List<Message> messages = receiveAll();
        assertThat(messages).hasSize(1);

        JsonNode batch = om.readTree(messages.getFirst().body());
        assertThat(batch.isArray()).as("본문은 알림 묶음 배열이다").isTrue();
        assertThat(batch).hasSize(1);

        JsonNode item = batch.get(0);
        assertThat(item.get("userId").asText()).isEqualTo(userId.toString());
        assertThat(item.get("type").asText()).isEqualTo("APPEAL_RESULT");
        assertThat(item.get("toggleGroup").asText()).isEqualTo("ACCOUNT");
        assertThat(item.get("tab").asText()).isEqualTo("NOTIFICATION");
        assertThat(item.get("title").asText()).isEqualTo("이의가 받아들여졌어요");
        assertThat(item.get("body").asText())
                .isEqualTo("인증이 완료로 정정됐어요. 진행률과 연속 기록도 함께 되돌렸어요.");
        assertThat(item.get("deeplink").asText()).isEqualTo("ruleup://me/appeals");
        assertThat(item.get("id").asText()).isNotBlank();
    }

    @Test
    @DisplayName("푸시 만료 시각이 ISO-8601 로 실려 컨슈머 매퍼로 왕복한다 — 값이 없으면 필드 자체가 빠진다")
    void pushExpiresAtRoundTrip() throws Exception {
        UUID userId = newUser();
        java.time.Instant expiresAt = java.time.Instant.parse("2026-12-09T12:00:00Z");
        txTemplate.executeWithoutResult(t -> publisher.publishAll(List.of(
                NotificationEvent.of(userId, NotificationType.APPEAL_RESULT,
                        Map.of(NotificationParams.APPEAL_ID, "ap-" + SEQ.incrementAndGet()))
                        .withPushExpiresAt(expiresAt),
                NotificationEvent.of(userId, NotificationType.APPEAL_RESULT,
                        Map.of(NotificationParams.APPEAL_ID, "ap-" + SEQ.incrementAndGet())))));

        List<Message> messages = receiveAll();
        assertThat(messages).hasSize(1);
        JsonNode batch = om.readTree(messages.getFirst().body());
        assertThat(batch.get(0).get("pushExpiresAt").asText()).isEqualTo("2026-12-09T12:00:00Z");
        assertThat(batch.get(1).has("pushExpiresAt")).as("값이 없으면 필드를 싣지 않는다").isFalse();
        assertThat(batch.get(0).has("expiresAt")).as("편의 메서드는 직렬화되지 않는다").isFalse();

        // 컨슈머와 같은 매퍼(new ObjectMapper())로 읽는다
        NotificationMessage[] read = new ObjectMapper().readValue(messages.getFirst().body(), NotificationMessage[].class);
        assertThat(read[0].expiresAt()).isEqualTo(expiresAt);
        assertThat(read[1].expiresAt()).isNull();
    }

    @Test
    @DisplayName("필드가 없는 이전 메시지와 모르는 필드가 든 다음 메시지도 읽는다 — 배포 중 공존")
    void toleratesOldAndNewerShapes() throws Exception {
        String old = "[{\"id\":\"0192f6a0-0000-7000-8000-000000000001\",\"userId\":\"0192f6a0-0000-7000-8000-000000000002\","
                + "\"type\":\"ROUTINE_REMINDER\",\"toggleGroup\":\"NONE\",\"challengeId\":null,\"tab\":\"NOTIFICATION\","
                + "\"title\":\"t\",\"body\":\"b\",\"deeplink\":null,\"suppressKey\":null,\"targetToken\":null}]";
        NotificationMessage[] parsed = new ObjectMapper().readValue(old, NotificationMessage[].class);
        assertThat(parsed[0].pushExpiresAt()).isNull();
        assertThat(parsed[0].expiresAt()).isNull();

        String newer = old.replace("\"targetToken\":null", "\"targetToken\":null,\"somethingLater\":1");
        assertThat(new ObjectMapper().readValue(newer, NotificationMessage[].class)).hasSize(1);
    }

    @Test
    @DisplayName("100건 묶음이 메시지 하나로 들어간다 — 수신이 호출당 10건이라 묶음이 처리량의 전제다")
    void hundredNotificationsBecomeOneMessage() throws Exception {
        List<NotificationEvent> events = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            events.add(NotificationEvent.of(newUser(), NotificationType.APPEAL_RESULT,
                    Map.of(NotificationParams.APPEAL_ID, "bulk-" + SEQ.incrementAndGet())));
        }
        txTemplate.executeWithoutResult(t -> publisher.publishAll(events));

        List<Message> messages = receiveAll();
        assertThat(messages).hasSize(1);
        assertThat(om.readTree(messages.getFirst().body())).hasSize(100);
    }

    @Test
    @DisplayName("101건이면 메시지 두 개로 나뉜다 — 묶음 상한이 100이다")
    void overflowSplitsIntoTwoMessages() {
        List<NotificationEvent> events = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            events.add(NotificationEvent.of(newUser(), NotificationType.APPEAL_RESULT,
                    Map.of(NotificationParams.APPEAL_ID, "split-" + SEQ.incrementAndGet())));
        }
        txTemplate.executeWithoutResult(t -> publisher.publishAll(events));

        assertThat(receiveAll()).hasSize(2);
    }

    @Test
    @DisplayName("운영 공지도 실제 SQS 푸시 큐에 들어간다")
    void announcementReachesTheQueue() {
        UUID userId = newUser();
        txTemplate.executeWithoutResult(t -> publisher.publish(NotificationEvent.authored(
                userId, NotificationType.ANNOUNCEMENT, "점검 안내", "본문",
                Map.of(NotificationParams.ANNOUNCEMENT_ID, "an-" + SEQ.incrementAndGet()))));

        assertThat(receiveAll()).singleElement().satisfies(message ->
                assertThat(message.body()).contains("ANNOUNCEMENT", "점검 안내"));
    }
}
