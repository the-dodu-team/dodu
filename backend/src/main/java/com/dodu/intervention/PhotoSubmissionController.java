package com.dodu.intervention;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.sql.Timestamp;
import java.util.UUID;

import com.dodu.intervention.dto.PhotoAttemptResponse;
import com.dodu.participant.service.ParticipantAuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.dodu.access.AccessCredentialHasher;

@RestController
@Tag(name = "사진 인증")
@RequestMapping("/api/promises/{promiseId}/photo-attempts")
public class PhotoSubmissionController {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final InterventionWindowPolicy windowPolicy;
    private final InterventionLifecycleGate lifecycleGate = new InterventionLifecycleGate();
    private final ParticipantAuthService authService;
    private final PhotoObjectWriter photoObjectWriter;
    private final PhotoUploadReservationService uploads;
    private final TransactionTemplate tx;
    // 이전: (JdbcTemplate, ParticipantAuthService, ObjectProvider<PhotoObjectWriter>).
    // 그다음: ApplicationEventPublisher를 직접 받았다. 업로드 예약의 확정·정리와 판정 요청은 PhotoUploadReservationService가 맡는다.
    @Autowired
    public PhotoSubmissionController(JdbcTemplate jdbc, ParticipantAuthService authService,
                                     ObjectProvider<PhotoObjectWriter> photoObjectWriters,
                                     PhotoUploadReservationService uploads,
                                     PlatformTransactionManager transactionManager) {
        this(jdbc, authService, Clock.systemUTC(), photoObjectWriters.getIfAvailable(), uploads, transactionManager);
    }

    PhotoSubmissionController(JdbcTemplate jdbc, ParticipantAuthService authService, Clock clock,
                              PhotoObjectWriter photoObjectWriter, PhotoUploadReservationService uploads,
                              PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.windowPolicy = new InterventionWindowPolicy(clock);
        this.authService = authService;
        this.photoObjectWriter = photoObjectWriter;
        this.uploads = uploads;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /**
     * 이전: 메서드 전체가 하나의 트랜잭션이라 저장소 업로드(최대 20초) 동안 DB 연결과 약속 행 잠금을 잡았다.
     * 이제 예약(짧은 트랜잭션) → 업로드(트랜잭션 밖) → 확정(짧은 트랜잭션)으로 나눈다.
     */
    @Operation(summary = "사진 제출")
    @PostMapping(consumes = "multipart/form-data")
    public PhotoAttemptResponse submit(
            @PathVariable UUID promiseId,
            @RequestHeader("Authorization") String authorization,
            @RequestParam UUID clientRequestId,
            @RequestParam String toolType,
            @RequestParam("photo") MultipartFile photo) {
        UUID participantId = participantFromBearer(authorization);
        if (photo == null || photo.isEmpty()) {
            throw error(HttpStatus.BAD_REQUEST, "PHOTO_REQUIRED");
        }
        if (!isSupportedPhotoType(photo.getContentType())) {
            throw error(HttpStatus.BAD_REQUEST, "PHOTO_TYPE_UNSUPPORTED");
        }
        if (toolType == null || toolType.isBlank() || toolType.length() > 32) {
            throw error(HttpStatus.BAD_REQUEST, "TOOL_TYPE_INVALID");
        }

        Instant now = clock.instant();
        byte[] content = readPhoto(photo);
        String contentType = photo.getContentType() == null ? "application/octet-stream" : photo.getContentType();
        String fingerprint = PhotoSubmissionFingerprint.sha256(content, contentType, toolType);
        String photoHash = sha256(content);

        Reservation reserved = tx.execute(status -> reserve(promiseId, participantId, clientRequestId, toolType,
                contentType, content.length, fingerprint, photoHash, now));
        if (!reserved.uploadRequired()) return reserved.response();

        try {
            photoObjectWriter.write(reserved.storageKey(), contentType, content);
        } catch (RuntimeException exception) {
            abandon(reserved, promiseId);
            throw error(HttpStatus.SERVICE_UNAVAILABLE, "PHOTO_STORAGE_UNAVAILABLE");
        }
        boolean confirmed;
        try {
            confirmed = uploads.confirm(reserved.response().attemptId(), promiseId,
                    new PhotoObjectReader.PhotoObject(contentType, content), clock.instant());
        } catch (RuntimeException exception) {
            abandon(reserved, promiseId);
            throw exception;
        }
        if (!confirmed) {
            abandon(reserved, promiseId);
            throw error(HttpStatus.CONFLICT, "PROMISE_NOT_ACTIVE");
        }
        return reserved.response();
    }

    /** 정리에 실패해도 예약 만료 후 정리 작업이 다시 처리하므로 원래 오류를 그대로 응답한다. */
    private void abandon(Reservation reserved, UUID promiseId) {
        try {
            uploads.abandon(reserved.response().attemptId(), promiseId, reserved.assetId(), reserved.storageKey(),
                    clock.instant());
        } catch (RuntimeException ignored) { }
    }

    private Reservation reserve(UUID promiseId, UUID participantId, UUID clientRequestId, String toolType,
                                String contentType, int byteSize, String fingerprint, String photoHash, Instant now) {
        PromiseRow promise = jdbc.query("""
                select p.scheduled_at, p.scheduled_date_kst, p.lifecycle_status, s.intervention_ends_at
                  from promise p
                  join participant participant on participant.id = p.participant_id
                  join study_period s on s.id = participant.study_period_id
                 where p.id = ? and p.participant_id = ? for update of p
                """, rs -> rs.next()
                        ? new PromiseRow(rs.getTimestamp("scheduled_at").toInstant(), rs.getObject("scheduled_date_kst", LocalDate.class),
                                rs.getString("lifecycle_status"),
                                rs.getTimestamp("intervention_ends_at") == null ? null : rs.getTimestamp("intervention_ends_at").toInstant())
                        : null, promiseId, participantId);
        if (promise == null) {
            throw error(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        }
        if ("Closed".equals(promise.lifecycleStatus()) || "Cancelled".equals(promise.lifecycleStatus())) {
            throw error(HttpStatus.CONFLICT, "PROMISE_NOT_ACTIVE");
        }
        // 접수 시각으로 마감을 판단하므로, 잠금을 기다리는 사이 마감 처리가 먼저 닫은 약속에는 새 attempt를 만들지 않는다.
        if ("AuthIncomplete".equals(promise.lifecycleStatus())) {
            throw error(HttpStatus.CONFLICT, "PHOTO_WINDOW_CLOSED");
        }
        if (promise.interventionEndsAt() == null || lifecycleGate.decide(now, promise.interventionEndsAt(), false)
                != InterventionLifecycleGate.Decision.NEW_WORK_ALLOWED) {
            throw error(HttpStatus.CONFLICT, "INTERVENTION_CLOSED");
        }
        // 이전: 여기서 시계를 다시 읽어, 잠금·연결을 기다리다 마감을 넘기면 마감 전에 접수한 사진도 거절했다(D04, PR #60 리뷰).
        if (windowPolicy.validateNewPhotoSubmission(promise.scheduledAt(), now) !=
                InterventionWindowPolicy.PhotoSubmissionDecision.ALLOWED) {
            throw error(HttpStatus.CONFLICT, "PHOTO_WINDOW_CLOSED");
        }

        boolean usedOnAnotherDay = jdbc.queryForObject("""
                select exists(
                    select 1
                      from auth_attempt a
                      join photo_asset asset on asset.id = a.photo_asset_id
                      join promise prior_promise on prior_promise.id = a.promise_id
                     where prior_promise.participant_id = ?
                       and prior_promise.scheduled_date_kst <> ?
                       and asset.sha256_hash = ?
                )
                """, Boolean.class, participantId, promise.scheduledDateKst(), photoHash);
        if (usedOnAnotherDay) {
            throw error(HttpStatus.CONFLICT, "PHOTO_ALREADY_USED_ON_ANOTHER_DAY");
        }

        ExistingAttempt existing = jdbc.query("""
                select id, request_fingerprint, processing_status, request_received_at, upload_lease_until
                  from auth_attempt
                 where promise_id = ? and client_request_id = ?
                """, rs -> rs.next() ? new ExistingAttempt(
                        rs.getObject("id", UUID.class), rs.getString("request_fingerprint"),
                        rs.getString("processing_status"), rs.getTimestamp("request_received_at").toInstant(),
                        rs.getTimestamp("upload_lease_until") != null) : null,
                promiseId, clientRequestId);
        if (existing != null) {
            if (!existing.requestFingerprint().equals(fingerprint)) {
                throw error(HttpStatus.CONFLICT, "PHOTO_REQUEST_KEY_REUSED");
            }
            // 이전: 같은 요청이 겹치면 약속 행 잠금에서 앞 요청의 업로드를 기다렸다. 이제는 기다리지 않고 처리 중으로 알린다.
            if (existing.uploading()) throw error(HttpStatus.CONFLICT, "PHOTO_EVALUATION_IN_PROGRESS");
            uploads.enqueue(existing.id(), promiseId, null, now);
            return Reservation.done(new PhotoAttemptResponse(existing.id(), promiseId, existing.processingStatus(),
                    existing.requestReceivedAt()));
        }

        UUID assetId = UUID.randomUUID();
        String storageKey = UUID.randomUUID().toString();
        jdbc.update("""
                insert into photo_asset(id, storage_key, content_type, byte_size, sha256_hash, received_at)
                values (?, ?, ?, ?, ?, ?)
                """, assetId, storageKey, contentType, byteSize, photoHash, timestamp(now));
        jdbc.update("update photo_asset set delete_due_at = ? where id = ?",
                timestamp(PhotoRetentionWorker.deleteDueAt(promise.interventionEndsAt())), assetId);
        UUID attemptId = UUID.randomUUID();
        boolean uploadRequired = photoObjectWriter != null;
        // 같은 요청 키는 위에서 약속 행을 잠근 채 확인했으므로 여기서 겹치지 않는다(겹치면 유니크 제약으로 409).
        jdbc.update("""
                insert into auth_attempt(id, promise_id, client_request_id, request_fingerprint, tool_type,
                                         processing_status, request_received_at, valid_received_at, photo_asset_id,
                                         upload_lease_until)
                values (?, ?, ?, ?, ?, 'Evaluating', ?, ?, ?, ?)
                """, attemptId, promiseId, clientRequestId, fingerprint, toolType, timestamp(now), timestamp(now), assetId,
                // 접수 시각이 아니라 예약을 쓰는 시각부터 센다(잠금을 오래 기다리면 시작부터 만료될 수 있다).
                uploadRequired ? timestamp(clock.instant().plus(PhotoUploadReservationService.UPLOAD_LEASE)) : null);
        PhotoAttemptResponse response = new PhotoAttemptResponse(attemptId, promiseId, "Evaluating", now);
        if (uploadRequired) return new Reservation(response, assetId, storageKey);
        uploads.enqueue(attemptId, promiseId, null, now);
        return Reservation.done(response);
    }

    private static byte[] readPhoto(MultipartFile photo) {
        try {
            return photo.getBytes();
        } catch (java.io.IOException e) {
            throw error(HttpStatus.BAD_REQUEST, "PHOTO_READ_FAILED");
        }
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ErrorResponse> concurrentEvaluation(DataIntegrityViolationException ignored) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new ErrorResponse("PHOTO_EVALUATION_IN_PROGRESS"));
    }

    private UUID participantFromBearer(String authorization) {
        return authService.authenticate(authorization).participant().id();
    }

    private static ResponseStatusException error(HttpStatus status, String code) {
        return new ResponseStatusException(status, code);
    }

    private static Timestamp timestamp(Instant instant) { return Timestamp.from(instant); }

    private static boolean isSupportedPhotoType(String contentType) {
        return "image/jpeg".equalsIgnoreCase(contentType)
                || "image/jpg".equalsIgnoreCase(contentType)
                || "image/png".equalsIgnoreCase(contentType);
    }

    private static String sha256(byte[] content) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }

    public record ErrorResponse(String code) { }
    private record PromiseRow(Instant scheduledAt, LocalDate scheduledDateKst, String lifecycleStatus, Instant interventionEndsAt) { }
    private record ExistingAttempt(UUID id, String requestFingerprint, String processingStatus, Instant requestReceivedAt,
                                   boolean uploading) { }
    /** assetId가 null이면 업로드가 필요 없는 응답이다. */
    private record Reservation(PhotoAttemptResponse response, UUID assetId, String storageKey) {
        static Reservation done(PhotoAttemptResponse response) { return new Reservation(response, null, null); }
        boolean uploadRequired() { return assetId != null; }
    }
}
