package com.dodu.intervention;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.dodu.participant.domain.SecretHasher;
import com.dodu.participant.domain.SessionToken;
import com.dodu.promise.PromiseLifecycleService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 사진 업로드를 트랜잭션 밖에서 할 때의 경계(연결 점유, 마감, 실패, 중복, 철회, 중단)를 확인한다.
 * 연결 풀을 2개로 줄여, 업로드가 연결을 잡으면 바로 드러나게 한다. 주기 작업은 직접 호출해 순서를 고정한다.
 */
@SpringBootTest(properties = {
        "spring.datasource.hikari.maximum-pool-size=2",
        "spring.datasource.hikari.connection-timeout=2000",
        "dodu.photo-recovery.worker-delay-ms=3600000",
        "dodu.photo-upload.sweep-delay-ms=3600000",
        "dodu.photo-retention.worker-delay-ms=3600000"
})
@Import(PhotoUploadReservationIntegrationTests.ContainerConfiguration.class)
class PhotoUploadReservationIntegrationTests {
    private static final Duration WINDOW = Duration.ofMinutes(30);

    @Autowired private WebApplicationContext context;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private SecretHasher secretHasher;
    @Autowired private ControlledWriter writer;
    @Autowired private PhotoUploadReservationService uploads;
    @Autowired private PhotoRetentionWorker retention;
    @Autowired private PromiseLifecycleService lifecycle;
    @Autowired private PlatformTransactionManager transactionManager;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
        writer.reset();
    }

    @AfterEach
    void releaseUploads() {
        writer.releaseAll();
    }

    @Test
    void slowUploadsDoNotHoldDatabaseConnections() throws Exception {
        writer.block(3);
        List<CompletableFuture<MockHttpServletResponse>> submissions = new ArrayList<>();
        for (int i = 0; i < 3; i++) submissions.add(submitAsync(session(Duration.ofMinutes(5)), UUID.randomUUID()));
        // 풀이 2개라 업로드가 연결을 잡으면 세 번째는 시작도 못 한다.
        assertTrue(writer.entered.await(10, TimeUnit.SECONDS));

        assertEquals(1, jdbc.queryForObject("select 1", Integer.class));

        writer.releaseAll();
        for (var submission : submissions) assertEquals(200, submission.get(10, TimeUnit.SECONDS).getStatus());
    }

    @Test
    void uploadCrossingTheDeadlineIsStillEvaluated() throws Exception {
        Session session = session(WINDOW.minusSeconds(3));
        writer.block(1);
        var submission = submitAsync(session, UUID.randomUUID());
        assertTrue(writer.entered.await(3, TimeUnit.SECONDS));

        waitPastDeadline(session);
        lifecycle.reconcile(session.participantId());
        assertEquals("Scheduled", promiseStatus(session));

        writer.releaseAll();
        assertEquals(200, submission.get(10, TimeUnit.SECONDS).getStatus());
        assertTrue(waitUntilCompleted(session));
    }

    @Test
    void failedUploadReleasesReservationAndSameRequestCanBeRetried() throws Exception {
        Session session = session(Duration.ofMinutes(5));
        UUID requestId = UUID.randomUUID();
        writer.failNext = true;

        MockHttpServletResponse failed = submit(session, requestId);
        // 컨트롤러는 503을 내지만 전역 예외 처리가 현재 5xx를 모두 500으로 바꾼다. 여기서는 서버 오류인지까지만 본다.
        assertEquals(5, failed.getStatus() / 100);
        assertEquals(0, attempts(session));
        assertEquals("Scheduled", promiseStatus(session));
        assertPhotoWaitsForDeletion(writer.lastKey);

        assertEquals(200, submit(session, requestId).getStatus());
        assertEquals(1, attempts(session));
    }

    @Test
    void failedUploadAfterDeadlineIsTechnicalFailureNotIncomplete() throws Exception {
        Session session = session(WINDOW.minusSeconds(3));
        writer.block(1);
        writer.failNext = true;
        var submission = submitAsync(session, UUID.randomUUID());
        assertTrue(writer.entered.await(3, TimeUnit.SECONDS));
        waitPastDeadline(session);

        writer.releaseAll();
        assertEquals(5, submission.get(10, TimeUnit.SECONDS).getStatus() / 100);
        lifecycle.reconcile(session.participantId());
        assertEquals("Closed", promiseStatus(session));
        assertEquals("TechFailed", value("select final_outcome from promise where id = ?", session.promiseId()));
        assertEquals("PHOTO_UPLOAD_FAILED", value("select technical_error_type from auth_attempt where promise_id = ?", session.promiseId()));
    }

    @Test
    void requestsDuringUploadGetInProgressAndDoNotStartEvaluation() throws Exception {
        Session session = session(Duration.ofMinutes(5));
        UUID requestId = UUID.randomUUID();
        writer.block(1);
        var submission = submitAsync(session, requestId);
        assertTrue(writer.entered.await(5, TimeUnit.SECONDS));

        for (UUID key : List.of(requestId, UUID.randomUUID())) {
            MockHttpServletResponse duplicate = submit(session, key);
            assertEquals(409, duplicate.getStatus());
            assertTrue(duplicate.getContentAsString().contains("PHOTO_EVALUATION_IN_PROGRESS"));
        }
        assertEquals(0, jobs(session));
        assertEquals(1, writer.calls);

        writer.releaseAll();
        assertEquals(200, submission.get(10, TimeUnit.SECONDS).getStatus());
        assertEquals(1, jobs(session));
        assertEquals(1, attempts(session));
    }

    @Test
    void withdrawalDuringUploadIsNotEvaluatedAndPhotoIsDeletedLater() throws Exception {
        Session session = session(Duration.ofMinutes(5));
        writer.block(1);
        var submission = submitAsync(session, UUID.randomUUID());
        assertTrue(writer.entered.await(5, TimeUnit.SECONDS));

        jdbc.update("update participant set lifecycle_status = 'Withdrawn', withdrawn_at = now() where id = ?", session.participantId());
        jdbc.update("update promise set lifecycle_status = 'Closed', final_outcome = 'Withdrawn' where id = ?", session.promiseId());
        jdbc.update("update photo_asset set delete_due_at = ? where storage_key = ?", Timestamp.from(Instant.now()), writer.lastKey);
        // 아직 저장소에 없는 사진을 지운 것으로 표시하면 나중에 도착한 사진이 남는다.
        retention.processDue(Instant.now().plusSeconds(1));
        assertNull(deletedAt(writer.lastKey));

        writer.releaseAll();
        assertEquals(409, submission.get(10, TimeUnit.SECONDS).getStatus());
        assertEquals(0, jobs(session));
        assertEquals(0, attempts(session));
        assertEquals("Withdrawn", value("select final_outcome from promise where id = ?", session.promiseId()));
        assertPhotoWaitsForDeletion(writer.lastKey);

        retention.processDue(Instant.now().plus(Duration.ofMinutes(6)));
        assertNotNull(deletedAt(writer.lastKey));
        assertTrue(writer.deleted.contains(writer.lastKey));
    }

    @Test
    void abandonedReservationIsSweptOnlyAfterLeaseAndAllowsRetake() throws Exception {
        Session session = session(Duration.ofMinutes(5));
        String key = crashedUpload(session, Instant.now());

        uploads.sweepExpired(Instant.now());
        assertEquals(1, attempts(session));

        uploads.sweepExpired(Instant.now().plus(PhotoUploadReservationService.UPLOAD_LEASE).plusSeconds(1));
        assertEquals(0, attempts(session));
        assertEquals("Scheduled", promiseStatus(session));
        assertPhotoWaitsForDeletion(key);
        assertEquals(200, submit(session, UUID.randomUUID()).getStatus());
    }

    @Test
    void abandonedReservationPastDeadlineBecomesTechnicalFailure() {
        Session session = session(WINDOW.plusMinutes(2));
        crashedUpload(session, Instant.now().minus(Duration.ofMinutes(3)));
        // 정리되기 전에는 인증 미완료로 닫지 않는다.
        lifecycle.reconcile(session.participantId());
        assertEquals("Scheduled", promiseStatus(session));

        uploads.sweepExpired(Instant.now());
        assertEquals("TechFailed", value("select final_outcome from promise where id = ?", session.promiseId()));
    }

    @Test
    void uploadFinishingAfterSweepDoesNotReviveTheReservation() throws Exception {
        Session session = session(Duration.ofMinutes(5));
        writer.block(1);
        var submission = submitAsync(session, UUID.randomUUID());
        assertTrue(writer.entered.await(5, TimeUnit.SECONDS));
        uploads.sweepExpired(Instant.now().plus(PhotoUploadReservationService.UPLOAD_LEASE).plusSeconds(1));
        jdbc.update("update photo_asset set deleted_at = now() where storage_key = ?", writer.lastKey);

        writer.releaseAll();
        assertEquals(409, submission.get(10, TimeUnit.SECONDS).getStatus());
        assertEquals(0, attempts(session));
        assertEquals(0, jobs(session));
        assertPhotoWaitsForDeletion(writer.lastKey);
    }

    @Test
    void confirmedPhotoIsNotAffectedByAbandon() throws Exception {
        Session session = session(Duration.ofMinutes(5));
        assertEquals(200, submit(session, UUID.randomUUID()).getStatus());
        UUID attemptId = jdbc.queryForObject("select id from auth_attempt where promise_id = ?", UUID.class, session.promiseId());
        UUID assetId = jdbc.queryForObject("select photo_asset_id from auth_attempt where id = ?", UUID.class, attemptId);
        Timestamp due = jdbc.queryForObject("select delete_due_at from photo_asset where id = ?", Timestamp.class, assetId);

        uploads.abandon(attemptId, session.promiseId(), assetId, writer.lastKey, Instant.now());

        assertEquals(1, attempts(session));
        assertEquals(due, jdbc.queryForObject("select delete_due_at from photo_asset where id = ?", Timestamp.class, assetId));
    }

    // PR #60 리뷰: 잠금을 기다리다 마감을 넘겨도 접수 시각으로 판단한다(D04).
    @Test
    void submissionReceivedBeforeDeadlineIsAcceptedEvenIfLockWaitCrossesIt() throws Exception {
        Session session = session(WINDOW.minusSeconds(4));
        var submission = whileHoldingPromise(session, () -> submitAsync(session, UUID.randomUUID()), () -> { });

        assertEquals(200, submission.get(10, TimeUnit.SECONDS).getStatus());
        assertTrue(waitUntilCompleted(session));
    }

    // 접수 시각으로만 판단하면, 잠금을 기다리는 사이 닫힌 약속에 새 attempt가 생길 수 있다.
    @Test
    void submissionDoesNotReserveOnPromiseClosedByDeadlineWhileWaiting() throws Exception {
        Session session = session(WINDOW.minusSeconds(4));
        var submission = whileHoldingPromise(session, () -> submitAsync(session, UUID.randomUUID()),
                () -> jdbc.update("update promise set lifecycle_status = 'AuthIncomplete', final_outcome = 'AuthIncomplete' where id = ?",
                        session.promiseId()));

        MockHttpServletResponse response = submission.get(10, TimeUnit.SECONDS);
        assertEquals(409, response.getStatus());
        assertTrue(response.getContentAsString().contains("PHOTO_WINDOW_CLOSED"));
        assertEquals(0, attempts(session));
        assertEquals("AuthIncomplete", promiseStatus(session));
        assertEquals(0, writer.calls);
    }

    @Test
    void uploadLeaseStartsAfterLockWait() throws Exception {
        Session session = session(WINDOW.minusSeconds(4));
        writer.block(1);
        var submission = whileHoldingPromise(session, () -> submitAsync(session, UUID.randomUUID()), () -> { });
        assertTrue(writer.entered.await(5, TimeUnit.SECONDS));

        double leaseSeconds = jdbc.queryForObject("""
                select extract(epoch from upload_lease_until - request_received_at) from auth_attempt where promise_id = ?
                """, Double.class, session.promiseId());
        // 접수 뒤 잠금을 기다린 시간(2초 이상)이 업로드 제한 시간에서 빠지지 않는다.
        assertTrue(leaseSeconds > PhotoUploadReservationService.UPLOAD_LEASE.toSeconds() + 2, "lease " + leaseSeconds);

        writer.releaseAll();
        assertEquals(200, submission.get(10, TimeUnit.SECONDS).getStatus());
    }

    @Test
    void sweepDecidesByTimeAfterLockWait() throws Exception {
        Session session = session(WINDOW.minusSeconds(4));
        crashedUpload(session, Instant.now().minus(Duration.ofMinutes(3)));
        var sweep = whileHoldingPromise(session,
                () -> CompletableFuture.supplyAsync(() -> uploads.sweepExpired(Instant.now()), task -> new Thread(task).start()),
                () -> { });

        sweep.get(10, TimeUnit.SECONDS);
        lifecycle.reconcile(session.participantId());
        assertEquals("TechFailed", value("select final_outcome from promise where id = ?", session.promiseId()));
        assertEquals(1, attempts(session));
    }

    // 판정 저장은 attempt → 약속 순서로 잠근다. 정리가 반대로 잠그면 교착으로 판정 결과가 롤백될 수 있다.
    @Test
    void abandonDoesNotDeadlockWithEvaluationSavingTheSameAttempt() throws Exception {
        Session session = session(Duration.ofMinutes(5));
        assertEquals(200, submit(session, UUID.randomUUID()).getStatus());
        assertTrue(waitUntilCompleted(session));
        UUID attemptId = jdbc.queryForObject("select id from auth_attempt where promise_id = ?", UUID.class, session.promiseId());
        UUID assetId = jdbc.queryForObject("select photo_asset_id from auth_attempt where id = ?", UUID.class, attemptId);

        CompletableFuture<Void> abandon = new TransactionTemplate(transactionManager).execute(status -> {
            jdbc.update("update auth_attempt set decided_at = now() where id = ?", attemptId);
            CompletableFuture<Void> running = CompletableFuture.runAsync(() ->
                    uploads.abandon(attemptId, session.promiseId(), assetId, writer.lastKey, Instant.now()), task -> new Thread(task).start());
            awaitLockWait();
            jdbc.update("update promise set updated_at = now() where id = ?", session.promiseId());
            return running;
        });

        abandon.get(10, TimeUnit.SECONDS);
        assertEquals(1, attempts(session));
    }

    private void awaitLockWait() {
        boolean waiting = false;
        for (int i = 0; i < 60 && !waiting; i++) {
            try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            waiting = jdbc.queryForObject("""
                    select exists(select 1 from pg_stat_activity
                                   where datname = current_database() and wait_event_type = 'Lock')
                    """, Boolean.class);
        }
        assertTrue(waiting, "must be waiting for a lock");
    }

    /** 약속 행을 잠근 채 action이 그 잠금에서 기다리는 것을 확인하고, 마감이 지난 뒤 beforeCommit을 실행하고 푼다. */
    private <T> CompletableFuture<T> whileHoldingPromise(Session session, java.util.function.Supplier<CompletableFuture<T>> action,
                                                         Runnable beforeCommit) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbc.queryForObject("select id from promise where id = ? for update", UUID.class, session.promiseId());
            CompletableFuture<T> running = action.get();
            try {
                boolean waiting = false;
                for (int i = 0; i < 30 && !waiting; i++) {
                    Thread.sleep(50);
                    waiting = jdbc.queryForObject("""
                            select exists(select 1 from pg_stat_activity
                                           where datname = current_database() and wait_event_type = 'Lock')
                            """, Boolean.class);
                }
                assertTrue(waiting, "action must be waiting for the promise lock before the deadline");
                waitPastDeadline(session);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            beforeCommit.run();
            return running;
        });
    }

    private MockHttpServletResponse submit(Session session, UUID requestId) throws Exception {
        return mockMvc.perform(multipart("/api/promises/" + session.promiseId() + "/photo-attempts")
                .file(new MockMultipartFile("photo", "sample.jpg", "image/jpeg", new byte[] {1, 2, 3}))
                .param("clientRequestId", requestId.toString()).param("toolType", "laptop")
                .header("Authorization", session.authorization())).andReturn().getResponse();
    }

    private CompletableFuture<MockHttpServletResponse> submitAsync(Session session, UUID requestId) {
        return CompletableFuture.supplyAsync(() -> {
            try { return submit(session, requestId); } catch (Exception e) { throw new IllegalStateException(e); }
        }, task -> new Thread(task).start());
    }

    /** 예약만 커밋되고 서버가 멈춘 상태를 만든다. */
    private String crashedUpload(Session session, Instant receivedAt) {
        UUID assetId = UUID.randomUUID();
        String key = UUID.randomUUID().toString();
        jdbc.update("insert into photo_asset(id, storage_key, content_type, byte_size, sha256_hash, received_at) values (?, ?, 'image/jpeg', 3, ?, ?)",
                assetId, key, "a".repeat(64), Timestamp.from(receivedAt));
        jdbc.update("""
                insert into auth_attempt(promise_id, client_request_id, request_fingerprint, tool_type, processing_status,
                                         request_received_at, valid_received_at, photo_asset_id, upload_lease_until)
                values (?, ?, 'crashed', 'laptop', 'Evaluating', ?, ?, ?, ?)
                """, session.promiseId(), UUID.randomUUID(), Timestamp.from(receivedAt), Timestamp.from(receivedAt), assetId,
                Timestamp.from(receivedAt.plus(PhotoUploadReservationService.UPLOAD_LEASE)));
        return key;
    }

    private Session session(Duration sinceStart) {
        Instant now = Instant.now();
        Instant start = now.minus(sinceStart);
        String suffix = UUID.randomUUID().toString();
        String token = SessionToken.generate(new SecureRandom());
        UUID studyId = UUID.randomUUID(), participantId = UUID.randomUUID(), deviceId = UUID.randomUUID();
        UUID policyId = UUID.randomUUID(), promiseId = UUID.randomUUID();
        jdbc.update("insert into study_period(id, code, intervention_ends_at) values (?, ?, ?)", studyId, "upload-" + suffix, Timestamp.from(now.plusSeconds(3_600)));
        jdbc.update("insert into policy_version(id, version, effective_from) values (?, ?, ?)", policyId, "upload-" + suffix, Timestamp.from(now.minusSeconds(60)));
        jdbc.update("insert into participant(id, study_period_id, public_code, lifecycle_status, enrolled_at) values (?, ?, ?, 'Active', ?)", participantId, studyId, "upload-" + suffix, Timestamp.from(now));
        jdbc.update("insert into participant_device(id, participant_id, device_key_hash, lifecycle_status, first_seen_at, last_seen_at) values (?, ?, ?, 'Active', ?, ?)", deviceId, participantId, "upload-device-" + suffix, Timestamp.from(now), Timestamp.from(now));
        jdbc.update("insert into participant_session(id, participant_id, participant_device_id, session_token_hash, lifecycle_status, issued_at, last_seen_at, expires_at) values (?, ?, ?, ?, 'Active', ?, ?, ?)", UUID.randomUUID(), participantId, deviceId, secretHasher.hash(token), Timestamp.from(now), Timestamp.from(now), Timestamp.from(now.plusSeconds(3_600)));
        jdbc.update("insert into promise(id, participant_id, policy_version_id, task_title, scheduled_at, scheduled_date_kst, tool_type, creation_type, lifecycle_status, auth_window_ends_at) values (?, ?, ?, 'upload task', ?, ?, 'laptop', 'NORMAL', 'Scheduled', ?)",
                promiseId, participantId, policyId, Timestamp.from(start), start.atZone(ZoneId.of("Asia/Seoul")).toLocalDate(), Timestamp.from(start.plus(WINDOW)));
        return new Session("Bearer " + token, participantId, promiseId);
    }

    private void waitPastDeadline(Session session) throws InterruptedException {
        Instant end = jdbc.queryForObject("select auth_window_ends_at from promise where id = ?", Timestamp.class, session.promiseId()).toInstant();
        Thread.sleep(Math.max(0, Duration.between(Instant.now(), end).toMillis()) + 200);
    }

    private boolean waitUntilCompleted(Session session) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            if ("Completed".equals(value("select processing_status from auth_attempt where promise_id = ?", session.promiseId()))) return true;
            Thread.sleep(100);
        }
        return false;
    }

    private void assertPhotoWaitsForDeletion(String key) {
        assertNull(deletedAt(key));
        Instant due = jdbc.queryForObject("select delete_due_at from photo_asset where storage_key = ?", Timestamp.class, key).toInstant();
        assertTrue(due.isBefore(Instant.now().plus(Duration.ofMinutes(10))), "due " + due);
    }

    private Timestamp deletedAt(String key) {
        return jdbc.queryForObject("select deleted_at from photo_asset where storage_key = ?", Timestamp.class, key);
    }

    private int attempts(Session s) { return jdbc.queryForObject("select count(*) from auth_attempt where promise_id = ?", Integer.class, s.promiseId()); }
    private int jobs(Session s) { return jdbc.queryForObject("select count(*) from photo_evaluation_job where promise_id = ?", Integer.class, s.promiseId()); }
    private String promiseStatus(Session s) { return value("select lifecycle_status from promise where id = ?", s.promiseId()); }
    private String value(String sql, UUID id) { return jdbc.queryForObject(sql, String.class, id); }

    private record Session(String authorization, UUID participantId, UUID promiseId) { }

    @TestConfiguration(proxyBeanMethods = false)
    static class ContainerConfiguration {
        @Bean @ServiceConnection
        PostgreSQLContainer postgresContainer() { return new PostgreSQLContainer("postgres:16-alpine"); }

        @Bean
        ControlledWriter controlledWriter() { return new ControlledWriter(); }

        @Bean @Primary
        PhotoEvaluationRecoveryHandler completingHandler() {
            return job -> PhotoEvaluationRecoveryHandler.RecoveryResult.completed("laptop", "model-test");
        }
    }

    /** 업로드를 멈추거나 실패시킨다. */
    static final class ControlledWriter implements PhotoObjectWriter {
        volatile CountDownLatch entered = new CountDownLatch(0);
        volatile CountDownLatch release = new CountDownLatch(0);
        volatile boolean failNext;
        volatile String lastKey;
        volatile int calls;
        final List<String> deleted = java.util.Collections.synchronizedList(new ArrayList<>());

        void reset() { releaseAll(); failNext = false; calls = 0; lastKey = null; deleted.clear(); }
        void block(int uploads) { entered = new CountDownLatch(uploads); release = new CountDownLatch(1); }
        void releaseAll() { release.countDown(); }

        @Override
        public String write(String storageKey, String contentType, byte[] bytes) {
            synchronized (this) { calls++; lastKey = storageKey; }
            CountDownLatch gate = release;
            entered.countDown();
            try { gate.await(30, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (failNext) {
                failNext = false;
                throw new IllegalStateException("storage down");
            }
            return storageKey;
        }

        @Override
        public void delete(String storageKey) { deleted.add(storageKey); }
    }
}
